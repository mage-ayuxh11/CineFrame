package com.cineframe.camera.core

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.SurfaceTexture
import android.graphics.YuvImage
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureFailure
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.MeteringRectangle
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.Image
import android.media.ImageReader
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
import android.util.Range
import android.util.Size
import android.view.Surface
import androidx.exifinterface.media.ExifInterface
import com.cineframe.camera.processing.ColorGradeEngine
import com.cineframe.camera.processing.ColorGradeParams
import com.cineframe.camera.processing.CubeLutData
import com.cineframe.camera.processing.FrameExportStyle
import com.cineframe.camera.processing.YuvBurstDenoiser
import com.cineframe.camera.storage.SavedPhoto
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs
import kotlin.math.pow
import kotlin.math.roundToInt

enum class WhiteBalancePreset(val label: String, val mode: Int) {
    AUTO("AUTO", CameraMetadata.CONTROL_AWB_MODE_AUTO),
    DAYLIGHT("DAY", CameraMetadata.CONTROL_AWB_MODE_DAYLIGHT),
    CLOUDY("CLOUD", CameraMetadata.CONTROL_AWB_MODE_CLOUDY_DAYLIGHT),
    TUNGSTEN("TUNG", CameraMetadata.CONTROL_AWB_MODE_INCANDESCENT),
    FLUORESCENT("FLUOR", CameraMetadata.CONTROL_AWB_MODE_FLUORESCENT)
}

enum class FlickerPreset(val label: String, val mode: Int) {
    AUTO("AUTO", CameraMetadata.CONTROL_AE_ANTIBANDING_MODE_AUTO),
    HZ_50("50Hz", CameraMetadata.CONTROL_AE_ANTIBANDING_MODE_50HZ),
    HZ_60("60Hz", CameraMetadata.CONTROL_AE_ANTIBANDING_MODE_60HZ)
}

enum class ProcessingLevel(val label: String) {
    HQ("HQ"),
    FAST("FAST"),
    OFF("OFF")
}

data class ProCaptureConfig(
    val torchOn: Boolean = false,
    val wbPreset: WhiteBalancePreset = WhiteBalancePreset.AUTO,
    val wbLocked: Boolean = false,
    val flicker: FlickerPreset = FlickerPreset.HZ_50,
    val nrLevel: ProcessingLevel = ProcessingLevel.HQ,
    val sharpLevel: ProcessingLevel = ProcessingLevel.HQ,
    val jpegQuality: Int = 97
)

data class ActiveCameraState(
    val cameraId: String = "",
    val facing: String = "",
    val previewSize: String = "",
    val captureSize: String = "",
    val zoomRatio: Float = 1f,
    val maxZoom: Float = 4f,
    val evIndex: Int = 0,
    val evMin: Int = -12,
    val evMax: Int = 12,
    val evStep: Float = 0.1f,
    val aeAfLocked: Boolean = false,
    val lastSwitchMs: Long = 0L,
    val isHighResActive: Boolean = false,
    val isCapturing: Boolean = false,
    val isMerging: Boolean = false,
    val status: String = "Initializing..."
)

private class CapturedYuvFrame(
    val timestampNs: Long,
    val width: Int,
    val height: Int,
    val yBuffer: ByteBuffer,
    val uBuffer: ByteBuffer,
    val vBuffer: ByteBuffer
)

private class MatchedYuvFrame(
    val frame: CapturedYuvFrame,
    val result: TotalCaptureResult?
)

private class BurstCaptureSession(
    val burstId: Int,
    val cameraId: String,
    val facing: String,
    val characteristics: CameraCharacteristics,
    val userEvIndex: Int,
    val burstEvIndex: Int,
    val userAeLocked: Boolean,
    val userWbLocked: Boolean,
    val preBurstIso: Int?,
    val preBurstExpNs: Long?,
    val isLowLight: Boolean,
    val jpegOrientation: Int,
    val zoomRatio: Float,
    val isUltraWide: Boolean,
    val grade: ColorGradeParams,
    val cubeLut: CubeLutData?,
    val frameStyle: FrameExportStyle,
    val debugSaveFrames: Boolean,
    val expectedCount: Int = 6
) {
    val imagesByTimestamp = LinkedHashMap<Long, CapturedYuvFrame>()
    val resultsByTimestamp = LinkedHashMap<Long, TotalCaptureResult>()
    val matchedFrames = ArrayList<MatchedYuvFrame>(expectedCount)
    var failedResultCount: Int = 0
    var exposureLogged: Boolean = false
    var previewRestored: Boolean = false
    var finalized: Boolean = false

    fun onImage(frame: CapturedYuvFrame) {
        if (finalized) return
        val res = resultsByTimestamp.remove(frame.timestampNs)
        if (res != null) {
            matchedFrames.add(MatchedYuvFrame(frame, res))
        } else {
            imagesByTimestamp[frame.timestampNs] = frame
        }
    }

    fun onResult(result: TotalCaptureResult) {
        if (finalized) return
        val ts = result.get(CaptureResult.SENSOR_TIMESTAMP)
        if (ts == null) {
            failedResultCount++
            return
        }
        val img = imagesByTimestamp.remove(ts)
        if (img != null) {
            matchedFrames.add(MatchedYuvFrame(img, result))
        } else {
            resultsByTimestamp[ts] = result
        }
    }

    fun isComplete(): Boolean = matchedFrames.size + failedResultCount >= expectedCount
}

private enum class DeviceLifecycle {
    CLOSED,
    OPENING,
    OPEN,
    CLOSING
}

private data class CameraOpenRequest(
    val cameraId: String,
    val initialZoom: Float,
    val highResSize: Size?,
    val needsMaxPixelMode: Boolean,
    val generation: Int,
    val requestedAtMs: Long
)

class Camera2Controller(
    private val context: Context,
    private val onStateChanged: (ActiveCameraState) -> Unit,
    private val onPreviewGeometry: (width: Int, height: Int, sensorOrientation: Int) -> Unit,
    private val onNewSessionStarted: (generation: Int) -> Unit,
    private val onPhotoSaved: (SavedPhoto, lookName: String) -> Unit,
    private val onCaptureError: (String) -> Unit
) {

    private val cameraManager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private val ioExecutor = Executors.newSingleThreadExecutor()
    private val pendingMergeJobs = AtomicInteger(0)

    private var bgThread: HandlerThread? = null
    private var bgHandler: Handler? = null

    private var lifecycle: DeviceLifecycle = DeviceLifecycle.CLOSED
    private var pendingRequest: CameraOpenRequest? = null
    private var activeGeneration: Int = 0
    private var currentSwitchStartMs: Long = 0L
    private var lastSwitchDurationMs: Long = 0L
    private var closeFallbackRunnable: Runnable? = null

    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var previewBuilder: CaptureRequest.Builder? = null
    private var previewSurface: Surface? = null
    private var imageReader: ImageReader? = null
    private var activeSurfaceTexture: SurfaceTexture? = null

    private var currentCameraId: String = "0"
    private var currentCharacteristics: CameraCharacteristics? = null
    private var currentZoom: Float = 1f
    private var lastReportedZoomTenths: Int = 10
    private var maxZoom: Float = 4f
    private var currentEvIndex: Int = 0
    private var evMin: Int = -12
    private var evMax: Int = 12
    private var evStep: Float = 0.1f
    private var aeAfLocked: Boolean = false
    private var proConfig: ProCaptureConfig = ProCaptureConfig()
    @Volatile private var deviceRotationDegrees: Int = 0
    @Volatile private var displayRotationDegrees: Int = 0
    @Volatile private var debugSaveBurstFrames: Boolean = false
    private var activePreviewSize: Size = Size(1440, 1080)
    private var activeCaptureSize: Size = Size(4080, 3060)
    private var stdCaptureSize: Size = Size(4080, 3060)
    private var activeSessionFormat: Int = ImageFormat.JPEG
    private var useJpegFallbackSession: Boolean = false
    private var activeHighResSize: Size? = null
    private var activeNeedsMaxPixelMode: Boolean = false

    private var lastPreviewIso: Int? = null
    private var lastPreviewExposureNs: Long? = null

    private var isCapturing: Boolean = false
    private var stillFiredForCurrentShot: Boolean = false
    private var pendingGrade: ColorGradeParams = ColorGradeEngine.BUILTIN_PRESETS.first()
    private var pendingCubeLut: CubeLutData? = null
    private var pendingFrameStyle: FrameExportStyle = FrameExportStyle.OFF
    private var precaptureTimeoutRunnable: Runnable? = null
    private var burstTimeoutRunnable: Runnable? = null
    private var activeBurst: BurstCaptureSession? = null
    private var nextBurstId: Int = 0

    private var activeZoomRunnable: Runnable? = null
    private var focusResetRunnable: Runnable? = null
    private var pendingPinchZoom: Float? = null
    private var pinchFlushScheduled: Boolean = false

    private val repeatingPreviewCallback = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureCompleted(
            session: CameraCaptureSession,
            request: CaptureRequest,
            result: TotalCaptureResult
        ) {
            lastPreviewIso = result.get(CaptureResult.SENSOR_SENSITIVITY)
            lastPreviewExposureNs = result.get(CaptureResult.SENSOR_EXPOSURE_TIME)
        }
    }

    fun setDebugSaveBurstFrames(enabled: Boolean) {
        debugSaveBurstFrames = enabled
    }

    private fun isDebugBurstDumpEnabled(): Boolean {
        if (debugSaveBurstFrames) return true
        val extFlag = context.getExternalFilesDir(null)?.let { File(it, "debug_save_burst").exists() } == true
        if (extFlag) return true
        return context.getSharedPreferences("cineframe_debug", Context.MODE_PRIVATE)
            .getBoolean("save_yuv_burst", false)
    }

    fun setDeviceOrientation(degrees: Int) {
        deviceRotationDegrees = ((degrees % 360) + 360) % 360
    }

    fun setDisplayRotation(degrees: Int) {
        displayRotationDegrees = ((degrees % 360) + 360) % 360
    }

    fun updateProConfig(config: ProCaptureConfig) {
        val handler = bgHandler ?: run {
            proConfig = config
            return
        }
        handler.post {
            proConfig = config
            if (lifecycle != DeviceLifecycle.OPEN || isCapturing) return@post
            val session = captureSession ?: return@post
            val builder = previewBuilder ?: return@post
            val chars = currentCharacteristics ?: return@post
            applyQualityControls(builder, chars, isStillCapture = false)
            builder.set(CaptureRequest.CONTROL_AE_LOCK, aeAfLocked)
            try {
                session.setRepeatingRequest(builder.build(), repeatingPreviewCallback, handler)
                emitState("LIVE")
            } catch (_: Exception) {
            }
        }
    }

    fun start(
        surfaceTexture: SurfaceTexture,
        cameraId: String,
        initialZoom: Float = 1f,
        highResSize: Size? = null,
        needsMaxPixelMode: Boolean = false,
        generation: Int = 1
    ) {
        ensureThread()
        val now = SystemClock.uptimeMillis()
        bgHandler?.post {
            activeSurfaceTexture = surfaceTexture
            enqueueSwitchInternal(
                CameraOpenRequest(cameraId, initialZoom, highResSize, needsMaxPixelMode, generation, now)
            )
        }
    }

    fun switchCamera(
        cameraId: String,
        initialZoom: Float = 1f,
        highResSize: Size? = null,
        needsMaxPixelMode: Boolean = false,
        generation: Int
    ) {
        ensureThread()
        val now = SystemClock.uptimeMillis()
        bgHandler?.post {
            if (lifecycle == DeviceLifecycle.OPEN &&
                pendingRequest == null &&
                cameraId == currentCameraId &&
                highResSize == activeHighResSize &&
                needsMaxPixelMode == activeNeedsMaxPixelMode
            ) {
                activeGeneration = generation
                onNewSessionStarted(generation)
                if (abs(currentZoom - initialZoom) > 0.01f) {
                    animateZoomInternal(initialZoom, 260L)
                }
                return@post
            }

            enqueueSwitchInternal(
                CameraOpenRequest(cameraId, initialZoom, highResSize, needsMaxPixelMode, generation, now)
            )
        }
    }

    fun setExposureCompensation(evIndex: Int) {
        val handler = bgHandler ?: return
        handler.post {
            if (lifecycle != DeviceLifecycle.OPEN || isCapturing) return@post
            val session = captureSession ?: return@post
            val builder = previewBuilder ?: return@post
            val clamped = evIndex.coerceIn(evMin, evMax)
            currentEvIndex = clamped
            builder.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, clamped)
            try {
                session.setRepeatingRequest(builder.build(), repeatingPreviewCallback, handler)
                emitState("LIVE")
            } catch (_: Exception) {
            }
        }
    }

    private fun enqueueSwitchInternal(req: CameraOpenRequest) {
        activeGeneration = req.generation
        pendingRequest = req
        currentSwitchStartMs = req.requestedAtMs
        cancelZoomAnimation()

        when (lifecycle) {
            DeviceLifecycle.CLOSED -> {
                val next = pendingRequest ?: return
                pendingRequest = null
                openCameraInternal(next)
            }
            DeviceLifecycle.OPEN -> beginCloseCameraInternal()
            DeviceLifecycle.OPENING, DeviceLifecycle.CLOSING -> {}
        }
    }

    fun setZoomImmediate(zoom: Float) {
        val handler = bgHandler ?: return
        handler.post {
            if (lifecycle != DeviceLifecycle.OPEN) return@post
            val chars = currentCharacteristics ?: return@post
            if (chars.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_FRONT) return@post
            cancelZoomAnimation()
            pendingPinchZoom = zoom.coerceIn(1f, maxZoom)
            if (!pinchFlushScheduled) {
                pinchFlushScheduled = true
                handler.postDelayed({
                    pinchFlushScheduled = false
                    if (lifecycle != DeviceLifecycle.OPEN) return@postDelayed
                    val z = pendingPinchZoom ?: return@postDelayed
                    pendingPinchZoom = null
                    applyAndSubmitZoom(z, forceUiUpdate = false)
                }, 18L)
            }
        }
    }

    fun animateZoomTo(targetZoom: Float, durationMs: Long = 260L) {
        val handler = bgHandler ?: return
        handler.post {
            if (lifecycle != DeviceLifecycle.OPEN) return@post
            val chars = currentCharacteristics ?: return@post
            if (chars.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_FRONT) return@post
            animateZoomInternal(targetZoom, durationMs)
        }
    }

    private fun animateZoomInternal(targetZoom: Float, durationMs: Long) {
        val handler = bgHandler ?: return
        cancelZoomAnimation()
        val clampedTarget = targetZoom.coerceIn(1f, maxZoom)
        val startZoom = currentZoom.coerceAtLeast(1f)
        if (abs(clampedTarget - startZoom) < 0.01f) return

        val ratio = (clampedTarget / startZoom).toDouble()
        val startTime = SystemClock.uptimeMillis()

        val step = object : Runnable {
            override fun run() {
                if (lifecycle != DeviceLifecycle.OPEN) {
                    activeZoomRunnable = null
                    return
                }
                val elapsed = SystemClock.uptimeMillis() - startTime
                val t = (elapsed.toFloat() / durationMs.toFloat()).coerceIn(0f, 1f)
                val eased = if (t < 0.5f) {
                    4f * t * t * t
                } else {
                    1f - (-2f * t + 2f).toDouble().pow(3.0).toFloat() / 2f
                }
                val nextZoom = (startZoom.toDouble() * ratio.pow(eased.toDouble())).toFloat()
                val isFinal = t >= 1f
                applyAndSubmitZoom(if (isFinal) clampedTarget else nextZoom, forceUiUpdate = isFinal)

                if (!isFinal) {
                    handler.postDelayed(this, 18L)
                } else {
                    activeZoomRunnable = null
                }
            }
        }
        activeZoomRunnable = step
        handler.post(step)
    }

    fun tapToFocus(normX: Float, normY: Float, lockAeAf: Boolean = false) {
        val handler = bgHandler ?: return
        handler.post {
            if (lifecycle != DeviceLifecycle.OPEN || isCapturing) return@post
            val session = captureSession ?: return@post
            val builder = previewBuilder ?: return@post
            val chars = currentCharacteristics ?: return@post
            val activeRect = chars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE) ?: return@post

            val sensorOrientation = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
            val isFront = chars.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_FRONT

            val natX: Float
            val natY: Float
            when (displayRotationDegrees) {
                90 -> {
                    natX = 1f - normY
                    natY = normX
                }
                180 -> {
                    natX = 1f - normX
                    natY = 1f - normY
                }
                270 -> {
                    natX = normY
                    natY = 1f - normX
                }
                else -> {
                    natX = normX
                    natY = normY
                }
            }

            val sx: Float
            val sy: Float
            when (sensorOrientation) {
                90 -> {
                    sx = natY
                    sy = 1f - natX
                }
                270 -> {
                    sx = 1f - natY
                    sy = if (isFront) 1f - natX else natX
                }
                else -> {
                    sx = natX
                    sy = natY
                }
            }

            val cx = (sx * activeRect.width()).toInt().coerceIn(0, activeRect.width() - 1)
            val cy = (sy * activeRect.height()).toInt().coerceIn(0, activeRect.height() - 1)
            val halfSize = (minOf(activeRect.width(), activeRect.height()) * 0.08f).toInt().coerceAtLeast(80)
            val rect = Rect(
                (cx - halfSize).coerceAtLeast(0),
                (cy - halfSize).coerceAtLeast(0),
                (cx + halfSize).coerceAtMost(activeRect.width()),
                (cy + halfSize).coerceAtMost(activeRect.height())
            )
            val meteringRect = MeteringRectangle(rect, MeteringRectangle.METERING_WEIGHT_MAX - 1)

            val maxAfRegions = chars.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AF) ?: 0
            val maxAeRegions = chars.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AE) ?: 0
            val afModes = chars.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES) ?: IntArray(0)

            try {
                focusResetRunnable?.let { handler.removeCallbacks(it) }
                focusResetRunnable = null

                aeAfLocked = lockAeAf
                builder.set(CaptureRequest.CONTROL_AE_LOCK, lockAeAf)
                if (maxAfRegions > 0) builder.set(CaptureRequest.CONTROL_AF_REGIONS, arrayOf(meteringRect))
                if (maxAeRegions > 0) builder.set(CaptureRequest.CONTROL_AE_REGIONS, arrayOf(meteringRect))
                if (CameraMetadata.CONTROL_AF_MODE_AUTO in afModes) {
                    builder.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_AUTO)
                    builder.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_START)
                    session.capture(builder.build(), null, handler)
                    builder.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_IDLE)
                }
                session.setRepeatingRequest(builder.build(), repeatingPreviewCallback, handler)
                emitState("LIVE")

                if (!lockAeAf) {
                    val reset = Runnable {
                        if (lifecycle != DeviceLifecycle.OPEN || aeAfLocked || isCapturing) return@Runnable
                        val s = captureSession ?: return@Runnable
                        val b = previewBuilder ?: return@Runnable
                        if (CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE in afModes) {
                            b.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                        }
                        if (maxAfRegions > 0) b.set(CaptureRequest.CONTROL_AF_REGIONS, null)
                        if (maxAeRegions > 0) b.set(CaptureRequest.CONTROL_AE_REGIONS, null)
                        try {
                            s.setRepeatingRequest(b.build(), repeatingPreviewCallback, handler)
                        } catch (_: Exception) {
                        }
                    }
                    focusResetRunnable = reset
                    handler.postDelayed(reset, 3500L)
                }
            } catch (_: Exception) {
            }
        }
    }

    fun setAeAfLocked(locked: Boolean) {
        if (!locked) {
            unlockAeAf()
            return
        }
        val handler = bgHandler ?: return
        handler.post {
            if (lifecycle != DeviceLifecycle.OPEN || isCapturing) return@post
            val session = captureSession ?: return@post
            val builder = previewBuilder ?: return@post
            val chars = currentCharacteristics ?: return@post
            val afModes = chars.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES) ?: IntArray(0)
            focusResetRunnable?.let { handler.removeCallbacks(it) }
            focusResetRunnable = null
            aeAfLocked = true
            builder.set(CaptureRequest.CONTROL_AE_LOCK, true)
            if (CameraMetadata.CONTROL_AF_MODE_AUTO in afModes) {
                builder.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_AUTO)
                builder.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_IDLE)
            }
            try {
                session.setRepeatingRequest(builder.build(), repeatingPreviewCallback, handler)
                emitState("LIVE")
            } catch (_: Exception) {
            }
        }
    }

    fun unlockAeAf() {
        val handler = bgHandler ?: return
        handler.post {
            if (!aeAfLocked) return@post
            aeAfLocked = false
            if (lifecycle != DeviceLifecycle.OPEN) return@post
            val session = captureSession ?: return@post
            val builder = previewBuilder ?: return@post
            val chars = currentCharacteristics ?: return@post
            val afModes = chars.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES) ?: IntArray(0)
            val maxAfRegions = chars.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AF) ?: 0
            val maxAeRegions = chars.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AE) ?: 0
            builder.set(CaptureRequest.CONTROL_AE_LOCK, false)
            if (CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE in afModes) {
                builder.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
            }
            if (maxAfRegions > 0) builder.set(CaptureRequest.CONTROL_AF_REGIONS, null)
            if (maxAeRegions > 0) builder.set(CaptureRequest.CONTROL_AE_REGIONS, null)
            try {
                session.setRepeatingRequest(builder.build(), repeatingPreviewCallback, handler)
                emitState("LIVE")
            } catch (_: Exception) {
            }
        }
    }

    fun capturePhoto(grade: ColorGradeParams, cubeLut: CubeLutData?, frameStyle: FrameExportStyle) {
        val handler = bgHandler ?: return
        handler.post {
            if (lifecycle != DeviceLifecycle.OPEN || isCapturing) return@post
            val session = captureSession ?: return@post
            val builder = previewBuilder ?: return@post
            val chars = currentCharacteristics ?: return@post

            isCapturing = true
            stillFiredForCurrentShot = false
            pendingGrade = grade
            pendingCubeLut = cubeLut
            pendingFrameStyle = frameStyle
            emitState("CAPTURING")

            if (activeSessionFormat == ImageFormat.YUV_420_888) {
                startYuvBurstSequence(session, builder, chars, grade, cubeLut, frameStyle, handler)
                return@post
            }

            if (aeAfLocked) {
                fireStillCaptureInternal()
                return@post
            }

            try {
                builder.set(
                    CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER,
                    CameraMetadata.CONTROL_AE_PRECAPTURE_TRIGGER_START
                )
                val precaptureReq = builder.build()
                builder.set(
                    CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER,
                    CameraMetadata.CONTROL_AE_PRECAPTURE_TRIGGER_IDLE
                )

                val timeout = Runnable {
                    if (isCapturing && !stillFiredForCurrentShot) {
                        fireStillCaptureInternal()
                    }
                }
                precaptureTimeoutRunnable = timeout
                handler.postDelayed(timeout, 300L)

                session.capture(
                    precaptureReq,
                    object : CameraCaptureSession.CaptureCallback() {
                        override fun onCaptureCompleted(
                            session: CameraCaptureSession,
                            request: CaptureRequest,
                            result: TotalCaptureResult
                        ) {
                            val aeState = result.get(CaptureResult.CONTROL_AE_STATE)
                            val ready = aeState == null ||
                                aeState == CaptureResult.CONTROL_AE_STATE_CONVERGED ||
                                aeState == CaptureResult.CONTROL_AE_STATE_LOCKED ||
                                aeState == CaptureResult.CONTROL_AE_STATE_FLASH_REQUIRED
                            if (ready && isCapturing && !stillFiredForCurrentShot) {
                                fireStillCaptureInternal()
                            }
                        }
                    },
                    handler
                )
            } catch (_: Exception) {
                fireStillCaptureInternal()
            }
        }
    }

    private fun startYuvBurstSequence(
        session: CameraCaptureSession,
        builder: CaptureRequest.Builder,
        chars: CameraCharacteristics,
        grade: ColorGradeParams,
        cubeLut: CubeLutData?,
        frameStyle: FrameExportStyle,
        handler: Handler
    ) {
        val userEv = currentEvIndex
        val userAeLock = aeAfLocked
        val userWbLock = proConfig.wbLocked
        val preIso = lastPreviewIso
        val preExpNs = lastPreviewExposureNs
        val isLowLight = !userAeLock &&
            ((preIso ?: 0) > LOW_LIGHT_ISO_THRESHOLD || (preExpNs ?: 0L) > LOW_LIGHT_EXP_NS_THRESHOLD)

        val burstEv = if (userAeLock) {
            userEv
        } else if (isLowLight && evStep > 0f) {
            val minusOneEv = (-1f / evStep).roundToInt()
            minOf(userEv, minusOneEv).coerceIn(evMin, evMax)
        } else {
            userEv
        }

        val facing = when (chars.get(CameraCharacteristics.LENS_FACING)) {
            CameraCharacteristics.LENS_FACING_BACK -> "BACK"
            CameraCharacteristics.LENS_FACING_FRONT -> "FRONT"
            else -> "CAM"
        }
        val focal35 = computeEquiv35mm(chars)
        val isUw = facing == "BACK" && focal35 != null && focal35 <= 21

        val burstState = BurstCaptureSession(
            burstId = ++nextBurstId,
            cameraId = currentCameraId,
            facing = facing,
            characteristics = chars,
            userEvIndex = userEv,
            burstEvIndex = burstEv,
            userAeLocked = userAeLock,
            userWbLocked = userWbLock,
            preBurstIso = preIso,
            preBurstExpNs = preExpNs,
            isLowLight = isLowLight,
            jpegOrientation = computeJpegOrientation(chars),
            zoomRatio = currentZoom,
            isUltraWide = isUw,
            grade = grade,
            cubeLut = cubeLut,
            frameStyle = frameStyle,
            debugSaveFrames = isDebugBurstDumpEnabled()
        )

        Log.i(
            BURST_TAG,
            "burst#${burstState.burstId} start cam=$currentCameraId preIso=$preIso preExpMs=${preExpNs?.let { String.format(Locale.US, "%.1f", it / 1_000_000.0) }} lowLight=$isLowLight ev=$userEv->$burstEv aeLocked=$userAeLock"
        )

        if (userAeLock) {
            lockAeAwbAndFireBurst(burstState)
            return
        }

        try {
            val evChanged = burstEv != userEv
            if (evChanged) {
                builder.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, burstEv)
                builder.set(CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER, CameraMetadata.CONTROL_AE_PRECAPTURE_TRIGGER_IDLE)
                session.setRepeatingRequest(builder.build(), repeatingPreviewCallback, handler)
            }

            builder.set(
                CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER,
                CameraMetadata.CONTROL_AE_PRECAPTURE_TRIGGER_START
            )
            val precaptureReq = builder.build()
            builder.set(
                CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER,
                CameraMetadata.CONTROL_AE_PRECAPTURE_TRIGGER_IDLE
            )

            val waitMs = if (evChanged) 550L else 300L
            val timeout = Runnable {
                if (isCapturing && !stillFiredForCurrentShot) {
                    lockAeAwbAndFireBurst(burstState)
                }
            }
            precaptureTimeoutRunnable = timeout
            handler.postDelayed(timeout, waitMs)

            var settledFrames = 0
            val minFramesForEv = if (evChanged) 3 else 1
            session.capture(
                precaptureReq,
                object : CameraCaptureSession.CaptureCallback() {
                    override fun onCaptureCompleted(
                        session: CameraCaptureSession,
                        request: CaptureRequest,
                        result: TotalCaptureResult
                    ) {
                        lastPreviewIso = result.get(CaptureResult.SENSOR_SENSITIVITY) ?: lastPreviewIso
                        lastPreviewExposureNs = result.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: lastPreviewExposureNs
                        if (!isCapturing || stillFiredForCurrentShot) return

                        settledFrames++
                        val aeState = result.get(CaptureResult.CONTROL_AE_STATE)
                        val converged = aeState == null ||
                            aeState == CaptureResult.CONTROL_AE_STATE_CONVERGED ||
                            aeState == CaptureResult.CONTROL_AE_STATE_LOCKED ||
                            aeState == CaptureResult.CONTROL_AE_STATE_FLASH_REQUIRED
                        if (converged && settledFrames >= minFramesForEv) {
                            lockAeAwbAndFireBurst(burstState)
                        } else {
                            // Keep polling AE convergence over repeating preview until converged or timeout
                            try {
                                session.capture(builder.build(), this, handler)
                            } catch (_: Exception) {
                                lockAeAwbAndFireBurst(burstState)
                            }
                        }
                    }
                },
                handler
            )
        } catch (_: Exception) {
            lockAeAwbAndFireBurst(burstState)
        }
    }

    private fun lockAeAwbAndFireBurst(burstState: BurstCaptureSession) {
        val handler = bgHandler ?: return
        precaptureTimeoutRunnable?.let { handler.removeCallbacks(it) }
        precaptureTimeoutRunnable = null

        if (stillFiredForCurrentShot) return
        stillFiredForCurrentShot = true

        val camera = cameraDevice
        val session = captureSession
        val reader = imageReader
        val builder = previewBuilder
        val chars = currentCharacteristics
        if (lifecycle != DeviceLifecycle.OPEN || camera == null || session == null || reader == null || builder == null || chars == null) {
            isCapturing = false
            emitState("LIVE")
            return
        }

        val awbLockAvailable = chars.get(CameraCharacteristics.CONTROL_AWB_LOCK_AVAILABLE) == true

        try {
            // Lock AE and AWB on preview before sending the 6-frame burst
            builder.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, burstState.burstEvIndex)
            builder.set(CaptureRequest.CONTROL_AE_LOCK, true)
            if (awbLockAvailable) {
                builder.set(CaptureRequest.CONTROL_AWB_LOCK, true)
            }
            session.setRepeatingRequest(builder.build(), repeatingPreviewCallback, handler)

            val requests = ArrayList<CaptureRequest>(burstState.expectedCount)
            for (i in 0 until burstState.expectedCount) {
                val reqBuilder = camera.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                    addTarget(reader.surface)
                    set(CaptureRequest.CONTROL_CAPTURE_INTENT, CameraMetadata.CONTROL_CAPTURE_INTENT_STILL_CAPTURE)
                    applyBurstQualityControls(this, chars)
                    set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, burstState.burstEvIndex)
                    set(CaptureRequest.CONTROL_AE_LOCK, true)
                    if (awbLockAvailable) {
                        set(CaptureRequest.CONTROL_AWB_LOCK, true)
                    }
                    if (chars.get(CameraCharacteristics.LENS_FACING) != CameraCharacteristics.LENS_FACING_FRONT) {
                        applyZoomToRequest(this, chars, currentZoom)
                    }
                }
                requests.add(reqBuilder.build())
            }

            activeBurst = burstState
            val burstTimeout = Runnable {
                if (activeBurst === burstState && !burstState.finalized) {
                    finalizeBurst(burstState, timedOut = true)
                }
            }
            burstTimeoutRunnable = burstTimeout
            handler.postDelayed(burstTimeout, BURST_TIMEOUT_MS)

            session.captureBurst(
                requests,
                object : CameraCaptureSession.CaptureCallback() {
                    override fun onCaptureCompleted(
                        session: CameraCaptureSession,
                        request: CaptureRequest,
                        result: TotalCaptureResult
                    ) {
                        if (!burstState.exposureLogged) {
                            burstState.exposureLogged = true
                            val bIso = result.get(CaptureResult.SENSOR_SENSITIVITY)
                            val bExpNs = result.get(CaptureResult.SENSOR_EXPOSURE_TIME)
                            val isoDropped = burstState.preBurstIso != null && bIso != null && bIso < burstState.preBurstIso
                            val expDropped = burstState.preBurstExpNs != null && bExpNs != null && bExpNs < burstState.preBurstExpNs
                            Log.i(
                                BURST_TAG,
                                "burst#${burstState.burstId} frame0 iso=${burstState.preBurstIso}->$bIso(dropped=$isoDropped) expMs=${burstState.preBurstExpNs?.div(1_000_000.0)?.let { String.format(Locale.US, "%.1f", it) }}->${bExpNs?.div(1_000_000.0)?.let { String.format(Locale.US, "%.1f", it) }}(dropped=$expDropped)"
                            )
                        }
                        burstState.onResult(result)
                        if (burstState.isComplete() && !burstState.finalized) {
                            finalizeBurst(burstState, timedOut = false)
                        }
                    }

                    override fun onCaptureFailed(
                        session: CameraCaptureSession,
                        request: CaptureRequest,
                        failure: CaptureFailure
                    ) {
                        burstState.failedResultCount++
                        if (burstState.isComplete() && !burstState.finalized) {
                            finalizeBurst(burstState, timedOut = false)
                        }
                    }

                    override fun onCaptureSequenceCompleted(
                        session: CameraCaptureSession,
                        sequenceId: Int,
                        frameNumber: Long
                    ) {
                        restorePreviewAfterBurst(burstState)
                    }

                    override fun onCaptureSequenceAborted(session: CameraCaptureSession, sequenceId: Int) {
                        restorePreviewAfterBurst(burstState)
                        if (!burstState.finalized) {
                            finalizeBurst(burstState, timedOut = true)
                        }
                    }
                },
                handler
            )
        } catch (e: Exception) {
            restorePreviewAfterBurst(burstState)
            burstTimeoutRunnable?.let { handler.removeCallbacks(it) }
            burstTimeoutRunnable = null
            if (activeBurst === burstState) activeBurst = null
            Log.e(BURST_TAG, "captureBurst failed: ${e.message}")
            onCaptureError("Burst capture failed: ${e.message}")
        }
    }

    private fun restorePreviewAfterBurst(burstState: BurstCaptureSession) {
        if (burstState.previewRestored) return
        burstState.previewRestored = true

        val handler = bgHandler
        val session = captureSession
        val builder = previewBuilder
        val chars = currentCharacteristics
        if (lifecycle == DeviceLifecycle.OPEN && handler != null && session != null && builder != null && chars != null) {
            builder.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, burstState.userEvIndex)
            builder.set(CaptureRequest.CONTROL_AE_LOCK, burstState.userAeLocked)
            if (chars.get(CameraCharacteristics.CONTROL_AWB_LOCK_AVAILABLE) == true) {
                builder.set(CaptureRequest.CONTROL_AWB_LOCK, burstState.userWbLocked)
            }
            try {
                session.setRepeatingRequest(builder.build(), repeatingPreviewCallback, handler)
            } catch (_: Exception) {
            }
        }
        isCapturing = false
        emitState("LIVE")
    }

    private fun fireStillCaptureInternal() {
        val handler = bgHandler ?: return
        precaptureTimeoutRunnable?.let { handler.removeCallbacks(it) }
        precaptureTimeoutRunnable = null

        if (stillFiredForCurrentShot) return
        stillFiredForCurrentShot = true

        val camera = cameraDevice
        val session = captureSession
        val reader = imageReader
        val chars = currentCharacteristics
        if (lifecycle != DeviceLifecycle.OPEN || camera == null || session == null || reader == null || chars == null) {
            isCapturing = false
            emitState("LIVE")
            return
        }

        try {
            val jpegOrientation = computeJpegOrientation(chars)
            val stillBuilder = camera.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                addTarget(reader.surface)
                set(CaptureRequest.CONTROL_CAPTURE_INTENT, CameraMetadata.CONTROL_CAPTURE_INTENT_STILL_CAPTURE)
                applyQualityControls(this, chars, isStillCapture = true)
                set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, currentEvIndex)
                if (aeAfLocked) {
                    set(CaptureRequest.CONTROL_AE_LOCK, true)
                }
                if (activeNeedsMaxPixelMode && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    set(
                        CaptureRequest.SENSOR_PIXEL_MODE,
                        CameraMetadata.SENSOR_PIXEL_MODE_MAXIMUM_RESOLUTION
                    )
                }
                if (chars.get(CameraCharacteristics.LENS_FACING) != CameraCharacteristics.LENS_FACING_FRONT) {
                    applyZoomToRequest(this, chars, currentZoom)
                }
                set(CaptureRequest.JPEG_ORIENTATION, jpegOrientation)
                set(CaptureRequest.JPEG_QUALITY, 98.toByte())
            }

            session.capture(
                stillBuilder.build(),
                object : CameraCaptureSession.CaptureCallback() {
                    override fun onCaptureCompleted(
                        session: CameraCaptureSession,
                        request: CaptureRequest,
                        result: TotalCaptureResult
                    ) {
                        isCapturing = false
                        emitState("LIVE")
                    }
                },
                handler
            )
        } catch (e: Exception) {
            isCapturing = false
            emitState("LIVE")
            onCaptureError("Capture failed: ${e.message}")
        }
    }

    private fun computeJpegOrientation(chars: CameraCharacteristics): Int {
        val sensorOrientation = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
        val facing = chars.get(CameraCharacteristics.LENS_FACING)
        val sign = if (facing == CameraCharacteristics.LENS_FACING_FRONT) -1 else 1
        return (sensorOrientation + deviceRotationDegrees * sign + 360) % 360
    }

    fun stop() {
        val handler = bgHandler
        if (handler != null) {
            handler.post {
                pendingRequest = null
                activeGeneration++
                cancelZoomAnimation()
                activeSurfaceTexture = null
                forceCleanupResources()
            }
        } else {
            pendingRequest = null
            activeSurfaceTexture = null
            forceCleanupResources()
        }
        stopThread()
    }

    private fun cancelZoomAnimation() {
        activeZoomRunnable?.let { bgHandler?.removeCallbacks(it) }
        activeZoomRunnable = null
    }

    private fun applyAndSubmitZoom(zoom: Float, forceUiUpdate: Boolean) {
        if (isCapturing) return
        currentZoom = zoom
        val session = captureSession ?: return
        val builder = previewBuilder ?: return
        val chars = currentCharacteristics ?: return
        applyZoomToRequest(builder, chars, zoom)
        try {
            session.setRepeatingRequest(builder.build(), repeatingPreviewCallback, bgHandler)
            val tenths = (zoom * 10f).roundToInt()
            if (forceUiUpdate || tenths != lastReportedZoomTenths) {
                lastReportedZoomTenths = tenths
                emitState("LIVE")
            }
        } catch (_: Exception) {
        }
    }

    private fun ensureThread() {
        if (bgThread == null) {
            bgThread = HandlerThread("CineFrameCamera2").also {
                it.start()
                bgHandler = Handler(it.looper)
            }
        }
    }

    private fun stopThread() {
        bgThread?.quitSafely()
        try {
            bgThread?.join(500)
        } catch (_: InterruptedException) {
        }
        bgThread = null
        bgHandler = null
    }

    @SuppressLint("MissingPermission")
    private fun openCameraInternal(req: CameraOpenRequest) {
        val st = activeSurfaceTexture
        if (st == null) {
            lifecycle = DeviceLifecycle.CLOSED
            return
        }
        try {
            lifecycle = DeviceLifecycle.OPENING
            currentCameraId = req.cameraId
            activeHighResSize = req.highResSize
            activeNeedsMaxPixelMode = req.needsMaxPixelMode
            useJpegFallbackSession = false
            lastPreviewIso = null
            lastPreviewExposureNs = null
            currentEvIndex = 0
            aeAfLocked = false

            val chars = cameraManager.getCameraCharacteristics(req.cameraId)
            currentCharacteristics = chars

            val evRange = chars.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE)
            val evRational = chars.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP)
            evMin = evRange?.lower ?: -12
            evMax = evRange?.upper ?: 12
            evStep = evRational?.toFloat() ?: 0.1f

            val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            val jpegSizes = map?.getOutputSizes(ImageFormat.JPEG) ?: emptyArray()
            stdCaptureSize = jpegSizes.maxByOrNull { it.width.toLong() * it.height.toLong() }
                ?: Size(4080, 3060)

            val probedYuv = if (req.highResSize == null) {
                DeviceCapabilityProfiler.getVerifiedYuvSize(req.cameraId)
            } else {
                null
            }
            if (probedYuv != null) {
                activeSessionFormat = ImageFormat.YUV_420_888
                activeCaptureSize = probedYuv
            } else {
                activeSessionFormat = ImageFormat.JPEG
                activeCaptureSize = req.highResSize ?: stdCaptureSize
            }

            val previewSizes = map?.getOutputSizes(SurfaceTexture::class.java) ?: emptyArray()
            val captureRatio = activeCaptureSize.width.toDouble() / activeCaptureSize.height.toDouble()
            activePreviewSize = chooseBestPreviewSize(previewSizes, captureRatio)

            val sensorOrientation = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
            st.setDefaultBufferSize(activePreviewSize.width, activePreviewSize.height)
            onPreviewGeometry(activePreviewSize.width, activePreviewSize.height, sensorOrientation)

            maxZoom = computeMaxZoom(chars)
            currentZoom = req.initialZoom.coerceIn(1f, maxZoom)
            lastReportedZoomTenths = (currentZoom * 10f).roundToInt()
            emitState("Switching...")

            cameraManager.openCamera(
                req.cameraId,
                object : CameraDevice.StateCallback() {
                    override fun onOpened(camera: CameraDevice) {
                        cameraDevice = camera
                        if (pendingRequest != null || req.generation != activeGeneration || activeSurfaceTexture == null) {
                            beginCloseCameraInternal()
                            return
                        }
                        createCaptureSession(camera, chars, req.generation)
                    }

                    override fun onClosed(camera: CameraDevice) {
                        handleDeviceClosed(camera)
                    }

                    override fun onDisconnected(camera: CameraDevice) {
                        if (cameraDevice == camera) {
                            beginCloseCameraInternal()
                        } else {
                            try { camera.close() } catch (_: Exception) {}
                        }
                    }

                    override fun onError(camera: CameraDevice, error: Int) {
                        emitState("Recovering ($error)...")
                        if (cameraDevice == camera) {
                            beginCloseCameraInternal()
                        } else {
                            try { camera.close() } catch (_: Exception) {}
                            lifecycle = DeviceLifecycle.CLOSED
                            processPendingAfterClose()
                        }
                    }
                },
                bgHandler
            )
        } catch (e: Exception) {
            lifecycle = DeviceLifecycle.CLOSED
            emitState("Open failed: ${e.message}")
            onNewSessionStarted(req.generation)
            processPendingAfterClose()
        }
    }

    private fun createCaptureSession(camera: CameraDevice, chars: CameraCharacteristics, generation: Int) {
        val st = activeSurfaceTexture ?: run {
            beginCloseCameraInternal()
            return
        }
        val handler = bgHandler ?: return
        try {
            previewSurface?.release()
            val surface = Surface(st)
            previewSurface = surface

            imageReader?.close()
            val maxImgs = if (activeSessionFormat == ImageFormat.YUV_420_888) 8 else 3
            val reader = ImageReader.newInstance(
                activeCaptureSize.width,
                activeCaptureSize.height,
                activeSessionFormat,
                maxImgs
            ).apply {
                setOnImageAvailableListener({ r ->
                    if (activeSessionFormat == ImageFormat.YUV_420_888) {
                        onYuvImageAvailable(r)
                        return@setOnImageAvailableListener
                    }
                    val image = r.acquireLatestImage() ?: return@setOnImageAvailableListener
                    val bytes = try {
                        val buffer = image.planes[0].buffer
                        ByteArray(buffer.remaining()).also { buffer.get(it) }
                    } finally {
                        image.close()
                    }
                    val gradeToApply = pendingGrade
                    val lutToApply = pendingCubeLut
                    ioExecutor.execute {
                        try {
                            val saved = ColorGradeEngine.gradeAndSave(
                                context,
                                bytes,
                                gradeToApply,
                                lutToApply,
                                FrameExportStyle.OFF,
                                proConfig.jpegQuality
                            )
                            val label = lutToApply?.name ?: gradeToApply.name
                            onPhotoSaved(saved, label)
                        } catch (e: Exception) {
                            onCaptureError("Save failed: ${e.message}")
                        }
                    }
                }, handler)
            }
            imageReader = reader

            val builder = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                addTarget(surface)
                set(CaptureRequest.CONTROL_CAPTURE_INTENT, CameraMetadata.CONTROL_CAPTURE_INTENT_PREVIEW)
                applyQualityControls(this, chars, isStillCapture = false)
                set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, currentEvIndex)
                if (chars.get(CameraCharacteristics.LENS_FACING) != CameraCharacteristics.LENS_FACING_FRONT) {
                    applyZoomToRequest(this, chars, currentZoom)
                }
            }
            previewBuilder = builder

            val sessionConfig = SessionConfiguration(
                SessionConfiguration.SESSION_REGULAR,
                listOf(OutputConfiguration(surface), OutputConfiguration(reader.surface)),
                { runnable -> handler.post(runnable) },
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(session: CameraCaptureSession) {
                        if (cameraDevice != camera || pendingRequest != null || generation != activeGeneration) {
                            beginCloseCameraInternal()
                            return
                        }
                        captureSession = session
                        lifecycle = DeviceLifecycle.OPEN
                        try {
                            session.setRepeatingRequest(builder.build(), repeatingPreviewCallback, handler)
                            lastSwitchDurationMs = (SystemClock.uptimeMillis() - currentSwitchStartMs).coerceAtLeast(0L)
                            onNewSessionStarted(generation)
                            emitState("LIVE")
                        } catch (e: Exception) {
                            emitState("Preview error: ${e.message}")
                            beginCloseCameraInternal()
                        }
                    }

                    override fun onConfigureFailed(session: CameraCaptureSession) {
                        if (activeSessionFormat == ImageFormat.YUV_420_888 && !useJpegFallbackSession) {
                            fallbackToJpegSession(camera, chars, generation, "onConfigureFailed")
                        } else {
                            emitState("Reconfiguring...")
                            beginCloseCameraInternal()
                        }
                    }
                }
            )
            camera.createCaptureSession(sessionConfig)
        } catch (e: Exception) {
            if (activeSessionFormat == ImageFormat.YUV_420_888 && !useJpegFallbackSession) {
                fallbackToJpegSession(camera, chars, generation, e.message ?: "exception")
            } else {
                emitState("Session error: ${e.message}")
                beginCloseCameraInternal()
            }
        }
    }

    private fun fallbackToJpegSession(
        camera: CameraDevice,
        chars: CameraCharacteristics,
        generation: Int,
        reason: String
    ) {
        Log.w(BURST_TAG, "YUV session failed ($reason) on cam=$currentCameraId; falling back to JPEG session")
        useJpegFallbackSession = true
        activeSessionFormat = ImageFormat.JPEG
        activeCaptureSize = activeHighResSize ?: stdCaptureSize
        val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        val previewSizes = map?.getOutputSizes(SurfaceTexture::class.java) ?: emptyArray()
        val ratio = activeCaptureSize.width.toDouble() / activeCaptureSize.height.toDouble()
        activePreviewSize = chooseBestPreviewSize(previewSizes, ratio)
        activeSurfaceTexture?.setDefaultBufferSize(activePreviewSize.width, activePreviewSize.height)
        val sensorOrientation = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
        onPreviewGeometry(activePreviewSize.width, activePreviewSize.height, sensorOrientation)
        createCaptureSession(camera, chars, generation)
    }

    private fun onYuvImageAvailable(reader: ImageReader) {
        val image = try {
            reader.acquireNextImage()
        } catch (_: Exception) {
            null
        } ?: return

        try {
            val burst = activeBurst
            if (burst == null || burst.finalized) return

            val frame = extractTightYuvFrame(image)
            burst.onImage(frame)
            if (burst.isComplete() && !burst.finalized) {
                finalizeBurst(burst, timedOut = false)
            }
        } finally {
            image.close()
        }
    }

    private fun extractTightYuvFrame(image: Image): CapturedYuvFrame {
        val w = image.width
        val h = image.height
        val cw = (w + 1) / 2
        val ch = (h + 1) / 2
        val yBuf = copyPlaneTight(image.planes[0], w, h)
        val uBuf = copyPlaneTight(image.planes[1], cw, ch)
        val vBuf = copyPlaneTight(image.planes[2], cw, ch)
        return CapturedYuvFrame(
            timestampNs = image.timestamp,
            width = w,
            height = h,
            yBuffer = yBuf,
            uBuffer = uBuf,
            vBuffer = vBuf
        )
    }

    private fun copyPlaneTight(plane: Image.Plane, width: Int, height: Int): ByteBuffer {
        val src = plane.buffer.duplicate()
        src.clear()
        val rowStride = plane.rowStride
        val pixelStride = plane.pixelStride
        val dst = ByteBuffer.allocateDirect(width * height)

        if (pixelStride == 1 && rowStride == width) {
            val len = minOf(width * height, src.remaining())
            src.limit(src.position() + len)
            dst.put(src)
            dst.flip()
            return dst
        }

        val rowBytes = ByteArray(width)
        val rowSrcBuf = ByteArray(rowStride)
        val limit = src.capacity()

        for (r in 0 until height) {
            val rowOffset = r * rowStride
            if (rowOffset >= limit) break
            val available = minOf(rowStride, limit - rowOffset)
            src.position(rowOffset)
            if (pixelStride == 1) {
                val copyLen = minOf(width, available)
                src.get(rowBytes, 0, copyLen)
                dst.put(rowBytes, 0, copyLen)
            } else {
                src.get(rowSrcBuf, 0, available)
                var col = 0
                var sIdx = 0
                while (col < width && sIdx < available) {
                    rowBytes[col] = rowSrcBuf[sIdx]
                    col++
                    sIdx += pixelStride
                }
                dst.put(rowBytes, 0, col)
            }
        }
        dst.flip()
        return dst
    }

    private fun finalizeBurst(burst: BurstCaptureSession, timedOut: Boolean) {
        if (burst.finalized) return
        burst.finalized = true

        burstTimeoutRunnable?.let { bgHandler?.removeCallbacks(it) }
        burstTimeoutRunnable = null
        if (activeBurst === burst) activeBurst = null
        restorePreviewAfterBurst(burst)

        val framesToProcess: List<MatchedYuvFrame> = if (burst.matchedFrames.isNotEmpty()) {
            ArrayList(burst.matchedFrames)
        } else if (burst.imagesByTimestamp.isNotEmpty()) {
            burst.imagesByTimestamp.values.map { MatchedYuvFrame(it, null) }
        } else {
            emptyList()
        }
        burst.matchedFrames.clear()
        burst.imagesByTimestamp.clear()
        burst.resultsByTimestamp.clear()

        if (framesToProcess.isEmpty()) {
            Log.w(BURST_TAG, "burst#${burst.burstId} timedOut=$timedOut with 0 frames")
            onCaptureError("Burst capture timed out (0 frames)")
            return
        }

        val fallbackSingle = framesToProcess.size < BURST_MIN_FRAMES
        Log.i(
            BURST_TAG,
            "burst#${burst.burstId} collected=${framesToProcess.size}/${burst.expectedCount} timedOut=$timedOut fallbackSingle=$fallbackSingle"
        )

        val queued = pendingMergeJobs.incrementAndGet()
        emitState("LIVE")

        ioExecutor.execute {
            try {
                val frameCount = framesToProcess.size
                val baseLabel = burst.cubeLut?.name ?: burst.grade.name
                val canMerge = !fallbackSingle && queued <= 2

                if (burst.debugSaveFrames) {
                    val variances = DoubleArray(frameCount)
                    var dbgRef = 0
                    var bestV = -1.0
                    for (i in 0 until minOf(3, frameCount)) {
                        val v = computeYuvLaplacianVariance(framesToProcess[i].frame)
                        variances[i] = v
                        if (v > bestV) {
                            bestV = v
                            dbgRef = i
                        }
                    }
                    dumpBurstDebugFrames(burst, framesToProcess, variances, dbgRef)
                }

                if (canMerge) {
                    val yPlanes = Array(frameCount) { framesToProcess[it].frame.yBuffer }
                    val uPlanes = Array(frameCount) { framesToProcess[it].frame.uBuffer }
                    val vPlanes = Array(frameCount) { framesToProcess[it].frame.vBuffer }
                    val iso = framesToProcess.firstNotNullOfOrNull {
                        it.result?.get(CaptureResult.SENSOR_SENSITIVITY)
                    } ?: burst.preBurstIso ?: 100
                    val evOffset = burst.burstEvIndex * evStep

                    val t0 = SystemClock.uptimeMillis()
                    val merged = YuvBurstDenoiser.mergeBurst(
                        yPlanes = yPlanes,
                        uPlanes = uPlanes,
                        vPlanes = vPlanes,
                        width = framesToProcess[0].frame.width,
                        height = framesToProcess[0].frame.height,
                        iso = iso,
                        shadowLiftStrength = 0.25f,
                        evOffset = evOffset
                    )
                    val mergeMs = SystemClock.uptimeMillis() - t0

                    if (merged != null) {
                        val refResult = framesToProcess.getOrNull(merged.refIndex)?.result
                        if (framesToProcess is MutableList) {
                            framesToProcess.clear()
                        }
                        val saved = ColorGradeEngine.gradeAndSaveBitmap(
                            context = context,
                            bitmap = merged.bitmap,
                            grade = burst.grade,
                            cubeLut = burst.cubeLut,
                            frameStyle = FrameExportStyle.OFF,
                            jpegQuality = proConfig.jpegQuality,
                            populateExif = { exif ->
                                populateExifFromCaptureResult(exif, refResult, burst)
                            }
                        )
                        val totalMs = SystemClock.uptimeMillis() - t0
                        Log.i(
                            BURST_TAG,
                            String.format(
                                Locale.US,
                                "burst#%d merged %dF merge=%dms total=%dms refIdx=%d meanW=%.3f rej=%.1f%% saved=%s (%dKB)",
                                burst.burstId,
                                frameCount,
                                mergeMs,
                                totalMs,
                                merged.refIndex,
                                merged.meanTileWeight,
                                merged.rejectedTileFraction * 100.0,
                                saved.fileName,
                                saved.sizeKb
                            )
                        )
                        onPhotoSaved(saved, "$baseLabel (${frameCount}F)")
                        return@execute
                    }
                    Log.w(BURST_TAG, "burst#${burst.burstId} native merge failed; falling back to sharpest single frame")
                }

                // Fallback (< 3 frames, queue busy, or native merge failure): save sharpest single frame
                val candidates = framesToProcess.take(3)
                var refIdx = 0
                var bestVar = -1.0
                for (i in candidates.indices) {
                    val v = computeYuvLaplacianVariance(candidates[i].frame)
                    if (v > bestVar) {
                        bestVar = v
                        refIdx = i
                    }
                }
                val refMatched = framesToProcess[refIdx]
                if (framesToProcess is MutableList) {
                    framesToProcess.clear()
                }
                val jpegBytes = encodeYuvFrameToJpegWithExif(
                    frame = refMatched.frame,
                    result = refMatched.result,
                    burst = burst
                )

                val saved = ColorGradeEngine.gradeAndSave(
                    context = context,
                    jpegBytes = jpegBytes,
                    grade = burst.grade,
                    cubeLut = burst.cubeLut,
                    frameStyle = FrameExportStyle.OFF,
                    jpegQuality = proConfig.jpegQuality
                )
                val tag = if (fallbackSingle) "$baseLabel (1/$frameCount)" else "$baseLabel (ref#$refIdx)"
                Log.i(BURST_TAG, "burst#${burst.burstId} fallback saved ${saved.fileName} (${saved.sizeKb}KB) refIdx=$refIdx")
                onPhotoSaved(saved, tag)
            } catch (e: Exception) {
                Log.e(BURST_TAG, "burst#${burst.burstId} save failed: ${e.message}", e)
                onCaptureError("Save failed: ${e.message}")
            } finally {
                val remaining = pendingMergeJobs.decrementAndGet().coerceAtLeast(0)
                if (remaining == 0) {
                    emitState("LIVE")
                }
            }
        }
    }

    private fun computeYuvLaplacianVariance(frame: CapturedYuvFrame): Double {
        val w = frame.width
        val h = frame.height
        if (w < 8 || h < 8) return 0.0

        val x0 = w / 4
        val y0 = h / 4
        val cropW = (w / 2).coerceAtLeast(4)
        val cropH = (h / 2).coerceAtLeast(4)
        val yBuf = frame.yBuffer.duplicate()
        val crop = ByteArray(cropW * cropH)
        for (row in 0 until cropH) {
            yBuf.position((y0 + row) * w + x0)
            yBuf.get(crop, row * cropW, cropW)
        }

        var sum = 0.0
        var sumSq = 0.0
        var count = 0
        var y = 1
        while (y < cropH - 1) {
            val rOff = y * cropW
            var x = 1
            while (x < cropW - 1) {
                val idx = rOff + x
                val c = crop[idx].toInt() and 0xFF
                val n = crop[idx - cropW].toInt() and 0xFF
                val s = crop[idx + cropW].toInt() and 0xFF
                val l = crop[idx - 1].toInt() and 0xFF
                val r = crop[idx + 1].toInt() and 0xFF
                val lap = 4 * c - n - s - l - r
                sum += lap
                sumSq += (lap * lap).toDouble()
                count++
                x += 2
            }
            y += 2
        }
        if (count == 0) return 0.0
        val mean = sum / count
        return (sumSq / count) - mean * mean
    }

    private fun encodeYuvFrameToJpegWithExif(
        frame: CapturedYuvFrame,
        result: TotalCaptureResult?,
        burst: BurstCaptureSession
    ): ByteArray {
        val w = frame.width
        val h = frame.height
        val ySize = w * h
        val cw = (w + 1) / 2
        val ch = (h + 1) / 2
        val chromaLen = cw * ch

        val nv21 = ByteArray(ySize + chromaLen * 2)
        val yDup = frame.yBuffer.duplicate()
        yDup.clear()
        yDup.get(nv21, 0, minOf(ySize, yDup.remaining()))

        val uDup = frame.uBuffer.duplicate()
        val vDup = frame.vBuffer.duplicate()
        uDup.clear()
        vDup.clear()
        val uArr = ByteArray(chromaLen)
        val vArr = ByteArray(chromaLen)
        uDup.get(uArr, 0, minOf(chromaLen, uDup.remaining()))
        vDup.get(vArr, 0, minOf(chromaLen, vDup.remaining()))

        var outIdx = ySize
        for (i in 0 until chromaLen) {
            nv21[outIdx++] = vArr[i]
            nv21[outIdx++] = uArr[i]
        }

        val yuvImg = YuvImage(nv21, ImageFormat.NV21, w, h, null)
        val rawBaos = ByteArrayOutputStream(ySize / 3)
        yuvImg.compressToJpeg(Rect(0, 0, w, h), 98, rawBaos)
        val rawJpeg = rawBaos.toByteArray()

        val tempFile = File(context.cacheDir, "cf_burst_exif_${System.nanoTime()}.jpg")
        return try {
            FileOutputStream(tempFile).use { fos ->
                fos.write(rawJpeg)
                fos.flush()
            }
            writeExifFromCaptureResult(tempFile, result, burst)
            tempFile.readBytes()
        } finally {
            tempFile.delete()
        }
    }

    private fun writeExifFromCaptureResult(
        file: File,
        result: TotalCaptureResult?,
        burst: BurstCaptureSession
    ) {
        try {
            val exif = ExifInterface(file)
            populateExifFromCaptureResult(exif, result, burst)
            exif.saveAttributes()
        } catch (e: Exception) {
            Log.w(BURST_TAG, "writeExif failed: ${e.message}")
        }
    }

    private fun populateExifFromCaptureResult(
        exif: ExifInterface,
        result: TotalCaptureResult?,
        burst: BurstCaptureSession
    ) {
        val exifOrientation = when (burst.jpegOrientation) {
            90 -> ExifInterface.ORIENTATION_ROTATE_90
            180 -> ExifInterface.ORIENTATION_ROTATE_180
            270 -> ExifInterface.ORIENTATION_ROTATE_270
            else -> ExifInterface.ORIENTATION_NORMAL
        }
        exif.setAttribute(ExifInterface.TAG_ORIENTATION, exifOrientation.toString())
        exif.setAttribute(ExifInterface.TAG_MAKE, Build.MANUFACTURER)
        exif.setAttribute(ExifInterface.TAG_MODEL, Build.MODEL)
        val nowStr = SimpleDateFormat("yyyy:MM:dd HH:mm:ss", Locale.US).format(Date())
        exif.setAttribute(ExifInterface.TAG_DATETIME, nowStr)
        exif.setAttribute(ExifInterface.TAG_DATETIME_ORIGINAL, nowStr)
        exif.setAttribute(ExifInterface.TAG_DATETIME_DIGITIZED, nowStr)

        val chars = burst.characteristics
        val aperture = result?.get(CaptureResult.LENS_APERTURE)
            ?: chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_APERTURES)?.firstOrNull()
        if (aperture != null && aperture > 0f) {
            exif.setAttribute(ExifInterface.TAG_F_NUMBER, String.format(Locale.US, "%.2f", aperture))
        }

        val focal = result?.get(CaptureResult.LENS_FOCAL_LENGTH)
            ?: chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull()
        if (focal != null && focal > 0f) {
            exif.setAttribute(ExifInterface.TAG_FOCAL_LENGTH, "${(focal * 1000f).roundToInt()}/1000")
        }
        computeEquiv35mm(chars)?.let { eq35 ->
            exif.setAttribute(ExifInterface.TAG_FOCAL_LENGTH_IN_35MM_FILM, eq35.toString())
        }

        val expNs = result?.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: burst.preBurstExpNs
        if (expNs != null && expNs > 0L) {
            val sec = expNs / 1_000_000_000.0
            exif.setAttribute(ExifInterface.TAG_EXPOSURE_TIME, String.format(Locale.US, "%.8f", sec))
        }

        val iso = result?.get(CaptureResult.SENSOR_SENSITIVITY) ?: burst.preBurstIso
        if (iso != null && iso > 0) {
            exif.setAttribute(ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY, iso.toString())
        }

        val evBias = burst.burstEvIndex * evStep
        exif.setAttribute(ExifInterface.TAG_EXPOSURE_BIAS_VALUE, "${(evBias * 100f).roundToInt()}/100")
        exif.setAttribute(
            ExifInterface.TAG_WHITE_BALANCE,
            if (proConfig.wbPreset == WhiteBalancePreset.AUTO) "0" else "1"
        )
    }

    private fun dumpBurstDebugFrames(
        burst: BurstCaptureSession,
        frames: List<MatchedYuvFrame>,
        variances: DoubleArray,
        refIdx: Int
    ) {
        val baseDir = context.getExternalFilesDir("burst_debug") ?: return
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(Date())
        val dir = File(baseDir, "burst_${stamp}_cam${burst.cameraId}").apply { mkdirs() }
        val meta = StringBuilder()
        meta.append("cameraId=").append(burst.cameraId).append('\n')
        meta.append("facing=").append(burst.facing).append('\n')
        meta.append("width=").append(frames[0].frame.width).append('\n')
        meta.append("height=").append(frames[0].frame.height).append('\n')
        meta.append("format=I420_TIGHT\n")
        meta.append("jpegOrientation=").append(burst.jpegOrientation).append('\n')
        meta.append("userEvIndex=").append(burst.userEvIndex).append('\n')
        meta.append("burstEvIndex=").append(burst.burstEvIndex).append('\n')
        meta.append("evStep=").append(evStep).append('\n')
        meta.append("isLowLight=").append(burst.isLowLight).append('\n')
        meta.append("refIdx=").append(refIdx).append('\n')
        meta.append("frameCount=").append(frames.size).append('\n')

        for ((idx, matched) in frames.withIndex()) {
            val f = matched.frame
            val outFile = File(dir, "frame_$idx.yuv")
            FileOutputStream(outFile).use { fos ->
                val ch = fos.channel
                val yDup = f.yBuffer.duplicate().apply { clear() }
                val uDup = f.uBuffer.duplicate().apply { clear() }
                val vDup = f.vBuffer.duplicate().apply { clear() }
                while (yDup.hasRemaining()) ch.write(yDup)
                while (uDup.hasRemaining()) ch.write(uDup)
                while (vDup.hasRemaining()) ch.write(vDup)
                fos.flush()
            }
            val iso = matched.result?.get(CaptureResult.SENSOR_SENSITIVITY)
            val expNs = matched.result?.get(CaptureResult.SENSOR_EXPOSURE_TIME)
            meta.append("frame_").append(idx)
                .append(" ts=").append(f.timestampNs)
                .append(" iso=").append(iso)
                .append(" expNs=").append(expNs)
                .append(" lapVar=").append(String.format(Locale.US, "%.2f", variances[idx]))
                .append('\n')
        }
        File(dir, "metadata.txt").writeText(meta.toString())
        Log.i(BURST_TAG, "debug dumped ${frames.size} YUV frames to ${dir.absolutePath}")
    }

    private fun computeEquiv35mm(chars: CameraCharacteristics): Int? {
        val focal = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull() ?: return null
        val sensorSize = chars.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE) ?: return null
        if (sensorSize.width <= 0f) return null
        return (36f * focal / sensorSize.width).roundToInt()
    }

    private fun beginCloseCameraInternal() {
        val handler = bgHandler
        focusResetRunnable?.let { handler?.removeCallbacks(it) }
        focusResetRunnable = null
        precaptureTimeoutRunnable?.let { handler?.removeCallbacks(it) }
        precaptureTimeoutRunnable = null
        burstTimeoutRunnable?.let { handler?.removeCallbacks(it) }
        burstTimeoutRunnable = null
        activeBurst?.let { burst ->
            if (!burst.finalized && (burst.matchedFrames.isNotEmpty() || burst.imagesByTimestamp.isNotEmpty())) {
                finalizeBurst(burst, timedOut = true)
            } else {
                burst.finalized = true
                activeBurst = null
            }
        }
        cancelZoomAnimation()

        val dev = cameraDevice
        if (dev == null) {
            forceCleanupResources()
            processPendingAfterClose()
            return
        }

        if (lifecycle == DeviceLifecycle.CLOSING) return
        lifecycle = DeviceLifecycle.CLOSING

        try {
            captureSession?.stopRepeating()
        } catch (_: Exception) {
        }
        captureSession = null
        previewBuilder = null
        isCapturing = false

        try {
            dev.close()
        } catch (_: Exception) {
            handleDeviceClosed(dev)
            return
        }

        closeFallbackRunnable?.let { handler?.removeCallbacks(it) }
        val fallback = Runnable {
            if (lifecycle == DeviceLifecycle.CLOSING && cameraDevice == dev) {
                handleDeviceClosed(dev)
            }
        }
        closeFallbackRunnable = fallback
        handler?.postDelayed(fallback, 550L)
    }

    private fun handleDeviceClosed(camera: CameraDevice) {
        closeFallbackRunnable?.let { bgHandler?.removeCallbacks(it) }
        closeFallbackRunnable = null

        if (cameraDevice == camera) {
            cameraDevice = null
        }
        captureSession = null
        previewBuilder = null
        previewSurface?.release()
        previewSurface = null
        imageReader?.close()
        imageReader = null
        isCapturing = false
        lifecycle = DeviceLifecycle.CLOSED

        processPendingAfterClose()
    }

    private fun processPendingAfterClose() {
        val next = pendingRequest
        if (next != null && activeSurfaceTexture != null) {
            pendingRequest = null
            openCameraInternal(next)
        } else {
            onNewSessionStarted(activeGeneration)
        }
    }

    private fun forceCleanupResources() {
        closeFallbackRunnable?.let { bgHandler?.removeCallbacks(it) }
        closeFallbackRunnable = null
        focusResetRunnable?.let { bgHandler?.removeCallbacks(it) }
        focusResetRunnable = null
        precaptureTimeoutRunnable?.let { bgHandler?.removeCallbacks(it) }
        precaptureTimeoutRunnable = null
        burstTimeoutRunnable?.let { bgHandler?.removeCallbacks(it) }
        burstTimeoutRunnable = null
        activeBurst?.let {
            it.finalized = true
            it.imagesByTimestamp.clear()
            it.resultsByTimestamp.clear()
            it.matchedFrames.clear()
        }
        activeBurst = null
        try {
            captureSession?.stopRepeating()
        } catch (_: Exception) {
        }
        captureSession = null
        previewBuilder = null
        try {
            cameraDevice?.close()
        } catch (_: Exception) {
        }
        cameraDevice = null
        previewSurface?.release()
        previewSurface = null
        imageReader?.close()
        imageReader = null
        isCapturing = false
        lifecycle = DeviceLifecycle.CLOSED
    }

    private fun applyQualityControls(
        builder: CaptureRequest.Builder,
        chars: CameraCharacteristics,
        isStillCapture: Boolean
    ) {
        builder.set(CaptureRequest.CONTROL_MODE, CameraMetadata.CONTROL_MODE_AUTO)
        builder.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_ON)

        // Torch (Back camera only)
        val hasFlash = chars.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
        val isBack = chars.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK
        if (hasFlash && isBack) {
            builder.set(
                CaptureRequest.FLASH_MODE,
                if (proConfig.torchOn) CameraMetadata.FLASH_MODE_TORCH else CameraMetadata.FLASH_MODE_OFF
            )
        }

        // White Balance Preset + Lock
        val awbModes = chars.get(CameraCharacteristics.CONTROL_AWB_AVAILABLE_MODES) ?: IntArray(0)
        val desiredWb = if (proConfig.wbPreset.mode in awbModes) {
            proConfig.wbPreset.mode
        } else {
            CameraMetadata.CONTROL_AWB_MODE_AUTO
        }
        builder.set(CaptureRequest.CONTROL_AWB_MODE, desiredWb)
        if (chars.get(CameraCharacteristics.CONTROL_AWB_LOCK_AVAILABLE) == true) {
            builder.set(CaptureRequest.CONTROL_AWB_LOCK, proConfig.wbLocked)
        }

        if (!isStillCapture) {
            val fpsRanges = chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
            val bestRange = chooseLowNoiseFpsRange(fpsRanges)
            if (bestRange != null) {
                builder.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, bestRange)
            }
        }

        // Flicker-Free 50Hz / 60Hz / AUTO
        val antibanding = chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_ANTIBANDING_MODES) ?: IntArray(0)
        val desiredAbGrid = if (proConfig.flicker.mode in antibanding) {
            proConfig.flicker.mode
        } else {
            CameraMetadata.CONTROL_AE_ANTIBANDING_MODE_AUTO
        }
        if (desiredAbGrid in antibanding) {
            builder.set(CaptureRequest.CONTROL_AE_ANTIBANDING_MODE, desiredAbGrid)
        }

        val afModes = chars.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES) ?: IntArray(0)
        if (!aeAfLocked && CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE in afModes) {
            builder.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
        }

        val oisModes = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION) ?: IntArray(0)
        if (CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON in oisModes) {
            builder.set(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE, CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON)
        }

        val distModes = chars.get(CameraCharacteristics.DISTORTION_CORRECTION_AVAILABLE_MODES) ?: IntArray(0)
        val desiredDist = if (isStillCapture) CameraMetadata.DISTORTION_CORRECTION_MODE_HIGH_QUALITY else CameraMetadata.DISTORTION_CORRECTION_MODE_FAST
        when {
            desiredDist in distModes -> builder.set(CaptureRequest.DISTORTION_CORRECTION_MODE, desiredDist)
            CameraMetadata.DISTORTION_CORRECTION_MODE_FAST in distModes ->
                builder.set(CaptureRequest.DISTORTION_CORRECTION_MODE, CameraMetadata.DISTORTION_CORRECTION_MODE_FAST)
        }

        val shadingModes = chars.get(CameraCharacteristics.SHADING_AVAILABLE_MODES) ?: IntArray(0)
        val desiredShading = if (isStillCapture) CameraMetadata.SHADING_MODE_HIGH_QUALITY else CameraMetadata.SHADING_MODE_FAST
        if (desiredShading in shadingModes) builder.set(CaptureRequest.SHADING_MODE, desiredShading)

        val hotPixelModes = chars.get(CameraCharacteristics.HOT_PIXEL_AVAILABLE_HOT_PIXEL_MODES) ?: IntArray(0)
        val desiredHot = if (isStillCapture) CameraMetadata.HOT_PIXEL_MODE_HIGH_QUALITY else CameraMetadata.HOT_PIXEL_MODE_FAST
        if (desiredHot in hotPixelModes) builder.set(CaptureRequest.HOT_PIXEL_MODE, desiredHot)

        // User-Controlled In-Camera Noise Reduction Override
        val nrModes = chars.get(CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES) ?: IntArray(0)
        val desiredNr = when (proConfig.nrLevel) {
            ProcessingLevel.OFF -> CameraMetadata.NOISE_REDUCTION_MODE_OFF
            ProcessingLevel.FAST -> CameraMetadata.NOISE_REDUCTION_MODE_FAST
            ProcessingLevel.HQ -> if (isStillCapture) CameraMetadata.NOISE_REDUCTION_MODE_HIGH_QUALITY else CameraMetadata.NOISE_REDUCTION_MODE_FAST
        }
        when {
            desiredNr in nrModes -> builder.set(CaptureRequest.NOISE_REDUCTION_MODE, desiredNr)
            CameraMetadata.NOISE_REDUCTION_MODE_FAST in nrModes ->
                builder.set(CaptureRequest.NOISE_REDUCTION_MODE, CameraMetadata.NOISE_REDUCTION_MODE_FAST)
        }

        // User-Controlled In-Camera Edge Sharpening Override
        val edgeModes = chars.get(CameraCharacteristics.EDGE_AVAILABLE_EDGE_MODES) ?: IntArray(0)
        val desiredEdge = when (proConfig.sharpLevel) {
            ProcessingLevel.OFF -> CameraMetadata.EDGE_MODE_OFF
            ProcessingLevel.FAST -> CameraMetadata.EDGE_MODE_FAST
            ProcessingLevel.HQ -> if (isStillCapture) CameraMetadata.EDGE_MODE_HIGH_QUALITY else CameraMetadata.EDGE_MODE_FAST
        }
        when {
            desiredEdge in edgeModes -> builder.set(CaptureRequest.EDGE_MODE, desiredEdge)
            CameraMetadata.EDGE_MODE_FAST in edgeModes ->
                builder.set(CaptureRequest.EDGE_MODE, CameraMetadata.EDGE_MODE_FAST)
        }

        if (isStillCapture) {
            val toneModes = chars.get(CameraCharacteristics.TONEMAP_AVAILABLE_TONE_MAP_MODES) ?: IntArray(0)
            if (CameraMetadata.TONEMAP_MODE_HIGH_QUALITY in toneModes) {
                builder.set(CaptureRequest.TONEMAP_MODE, CameraMetadata.TONEMAP_MODE_HIGH_QUALITY)
            }
            builder.set(CaptureRequest.COLOR_CORRECTION_MODE, CameraMetadata.COLOR_CORRECTION_MODE_HIGH_QUALITY)
        }

        val abModes = chars.get(CameraCharacteristics.COLOR_CORRECTION_AVAILABLE_ABERRATION_MODES) ?: IntArray(0)
        val desiredAb = if (isStillCapture) CameraMetadata.COLOR_CORRECTION_ABERRATION_MODE_HIGH_QUALITY else CameraMetadata.COLOR_CORRECTION_ABERRATION_MODE_FAST
        if (desiredAb in abModes) builder.set(CaptureRequest.COLOR_CORRECTION_ABERRATION_MODE, desiredAb)
    }

    private fun applyBurstQualityControls(
        builder: CaptureRequest.Builder,
        chars: CameraCharacteristics
    ) {
        builder.set(CaptureRequest.CONTROL_MODE, CameraMetadata.CONTROL_MODE_AUTO)
        builder.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_ON)

        val hasFlash = chars.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
        val isBack = chars.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK
        if (hasFlash && isBack) {
            builder.set(
                CaptureRequest.FLASH_MODE,
                if (proConfig.torchOn) CameraMetadata.FLASH_MODE_TORCH else CameraMetadata.FLASH_MODE_OFF
            )
        }

        val awbModes = chars.get(CameraCharacteristics.CONTROL_AWB_AVAILABLE_MODES) ?: IntArray(0)
        val desiredWb = if (proConfig.wbPreset.mode in awbModes) {
            proConfig.wbPreset.mode
        } else {
            CameraMetadata.CONTROL_AWB_MODE_AUTO
        }
        if (desiredWb in awbModes) {
            builder.set(CaptureRequest.CONTROL_AWB_MODE, desiredWb)
        }

        val antibanding = chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_ANTIBANDING_MODES) ?: IntArray(0)
        val desiredAbGrid = if (proConfig.flicker.mode in antibanding) {
            proConfig.flicker.mode
        } else {
            CameraMetadata.CONTROL_AE_ANTIBANDING_MODE_AUTO
        }
        if (desiredAbGrid in antibanding) {
            builder.set(CaptureRequest.CONTROL_AE_ANTIBANDING_MODE, desiredAbGrid)
        }

        val afModes = chars.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES) ?: IntArray(0)
        if (!aeAfLocked && CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE in afModes) {
            builder.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
        }

        val oisModes = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION) ?: IntArray(0)
        if (CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON in oisModes) {
            builder.set(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE, CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON)
        }

        val distModes = chars.get(CameraCharacteristics.DISTORTION_CORRECTION_AVAILABLE_MODES) ?: IntArray(0)
        if (CameraMetadata.DISTORTION_CORRECTION_MODE_HIGH_QUALITY in distModes) {
            builder.set(CaptureRequest.DISTORTION_CORRECTION_MODE, CameraMetadata.DISTORTION_CORRECTION_MODE_HIGH_QUALITY)
        } else if (CameraMetadata.DISTORTION_CORRECTION_MODE_FAST in distModes) {
            builder.set(CaptureRequest.DISTORTION_CORRECTION_MODE, CameraMetadata.DISTORTION_CORRECTION_MODE_FAST)
        }

        val shadingModes = chars.get(CameraCharacteristics.SHADING_AVAILABLE_MODES) ?: IntArray(0)
        if (CameraMetadata.SHADING_MODE_HIGH_QUALITY in shadingModes) {
            builder.set(CaptureRequest.SHADING_MODE, CameraMetadata.SHADING_MODE_HIGH_QUALITY)
        }

        val hotPixelModes = chars.get(CameraCharacteristics.HOT_PIXEL_AVAILABLE_HOT_PIXEL_MODES) ?: IntArray(0)
        if (CameraMetadata.HOT_PIXEL_MODE_HIGH_QUALITY in hotPixelModes) {
            builder.set(CaptureRequest.HOT_PIXEL_MODE, CameraMetadata.HOT_PIXEL_MODE_HIGH_QUALITY)
        }

        // Edge OFF + NR MINIMAL (basic sensor cleanup without oil-painting), falling back to OFF
        val edgeModes = chars.get(CameraCharacteristics.EDGE_AVAILABLE_EDGE_MODES) ?: IntArray(0)
        when {
            CameraMetadata.EDGE_MODE_OFF in edgeModes ->
                builder.set(CaptureRequest.EDGE_MODE, CameraMetadata.EDGE_MODE_OFF)
            CameraMetadata.EDGE_MODE_FAST in edgeModes ->
                builder.set(CaptureRequest.EDGE_MODE, CameraMetadata.EDGE_MODE_FAST)
        }

        val nrModes = chars.get(CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES) ?: IntArray(0)
        when {
            CameraMetadata.NOISE_REDUCTION_MODE_MINIMAL in nrModes ->
                builder.set(CaptureRequest.NOISE_REDUCTION_MODE, CameraMetadata.NOISE_REDUCTION_MODE_MINIMAL)
            CameraMetadata.NOISE_REDUCTION_MODE_OFF in nrModes ->
                builder.set(CaptureRequest.NOISE_REDUCTION_MODE, CameraMetadata.NOISE_REDUCTION_MODE_OFF)
            CameraMetadata.NOISE_REDUCTION_MODE_FAST in nrModes ->
                builder.set(CaptureRequest.NOISE_REDUCTION_MODE, CameraMetadata.NOISE_REDUCTION_MODE_FAST)
            CameraMetadata.NOISE_REDUCTION_MODE_HIGH_QUALITY in nrModes ->
                builder.set(CaptureRequest.NOISE_REDUCTION_MODE, CameraMetadata.NOISE_REDUCTION_MODE_HIGH_QUALITY)
        }

        val abModes = chars.get(CameraCharacteristics.COLOR_CORRECTION_AVAILABLE_ABERRATION_MODES) ?: IntArray(0)
        if (CameraMetadata.COLOR_CORRECTION_ABERRATION_MODE_HIGH_QUALITY in abModes) {
            builder.set(CaptureRequest.COLOR_CORRECTION_ABERRATION_MODE, CameraMetadata.COLOR_CORRECTION_ABERRATION_MODE_HIGH_QUALITY)
        }
    }

    private fun chooseLowNoiseFpsRange(ranges: Array<Range<Int>>?): Range<Int>? {
        if (ranges == null || ranges.isEmpty()) return null
        val thirtyCap = ranges.filter { it.upper == 30 }
        if (thirtyCap.isNotEmpty()) {
            val ideal = thirtyCap.filter { it.lower in 12..16 }
            if (ideal.isNotEmpty()) return ideal.minByOrNull { abs(it.lower - 15) }
            return thirtyCap.minByOrNull { abs(it.lower - 15) }
        }
        return ranges.maxByOrNull { it.upper }
    }

    private fun applyZoomToRequest(
        builder: CaptureRequest.Builder,
        chars: CameraCharacteristics,
        zoom: Float
    ) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val range = chars.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)
            if (range != null) {
                builder.set(
                    CaptureRequest.CONTROL_ZOOM_RATIO,
                    zoom.coerceIn(range.lower, range.upper)
                )
                return
            }
        }
        val activeRect = chars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE) ?: return
        val cropW = (activeRect.width() / zoom).toInt().coerceAtLeast(1)
        val cropH = (activeRect.height() / zoom).toInt().coerceAtLeast(1)
        val left = (activeRect.width() - cropW) / 2
        val top = (activeRect.height() - cropH) / 2
        builder.set(CaptureRequest.SCALER_CROP_REGION, Rect(left, top, left + cropW, top + cropH))
    }

    private fun computeMaxZoom(chars: CameraCharacteristics): Float {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val range = chars.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)
            if (range != null) return range.upper.coerceAtMost(8f)
        }
        return (chars.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM) ?: 4f)
            .coerceAtLeast(1f)
            .coerceAtMost(8f)
    }

    private fun chooseBestPreviewSize(sizes: Array<Size>, targetRatio: Double): Size {
        if (sizes.isEmpty()) return Size(1440, 1080)
        val capped = sizes.filter { it.width <= 1440 && it.height <= 1080 }
        val pool = if (capped.isNotEmpty()) capped else sizes.toList()
        return pool
            .sortedWith(
                compareBy<Size> { abs((it.width.toDouble() / it.height.toDouble()) - targetRatio) }
                    .thenByDescending { it.width.toLong() * it.height.toLong() }
            )
            .first()
    }

    private fun emitState(status: String) {
        val facing = when (currentCharacteristics?.get(CameraCharacteristics.LENS_FACING)) {
            CameraCharacteristics.LENS_FACING_BACK -> "BACK"
            CameraCharacteristics.LENS_FACING_FRONT -> "FRONT"
            else -> "CAM"
        }
        onStateChanged(
            ActiveCameraState(
                cameraId = currentCameraId,
                facing = facing,
                previewSize = "${activePreviewSize.width}x${activePreviewSize.height}",
                captureSize = "${activeCaptureSize.width}x${activeCaptureSize.height}",
                zoomRatio = currentZoom,
                maxZoom = maxZoom,
                evIndex = currentEvIndex,
                evMin = evMin,
                evMax = evMax,
                evStep = evStep,
                aeAfLocked = aeAfLocked,
                lastSwitchMs = lastSwitchDurationMs,
                isHighResActive = activeHighResSize != null,
                isCapturing = isCapturing,
                isMerging = pendingMergeJobs.get() > 0,
                status = status
            )
        )
    }

    companion object {
        private const val BURST_TAG = "CineBurst"
        private const val BURST_MIN_FRAMES = 3
        private const val BURST_TIMEOUT_MS = 4000L
        private const val LOW_LIGHT_ISO_THRESHOLD = 800
        private const val LOW_LIGHT_EXP_NS_THRESHOLD = 33_333_333L
    }
}

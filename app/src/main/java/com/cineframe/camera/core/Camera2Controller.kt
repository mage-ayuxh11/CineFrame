package com.cineframe.camera.core

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.MeteringRectangle
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.ImageReader
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Range
import android.util.Size
import android.view.Surface
import com.cineframe.camera.processing.ColorGradeEngine
import com.cineframe.camera.processing.ColorGradeParams
import com.cineframe.camera.processing.CubeLutData
import com.cineframe.camera.processing.FrameExportStyle
import com.cineframe.camera.storage.SavedPhoto
import java.util.concurrent.Executors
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
    val sharpLevel: ProcessingLevel = ProcessingLevel.HQ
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
    val status: String = "Initializing..."
)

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
    private var activePreviewSize: Size = Size(1440, 1080)
    private var activeCaptureSize: Size = Size(4080, 3060)
    private var activeHighResSize: Size? = null
    private var activeNeedsMaxPixelMode: Boolean = false

    private var isCapturing: Boolean = false
    private var stillFiredForCurrentShot: Boolean = false
    private var pendingGrade: ColorGradeParams = ColorGradeEngine.BUILTIN_PRESETS.first()
    private var pendingCubeLut: CubeLutData? = null
    private var pendingFrameStyle: FrameExportStyle = FrameExportStyle.OFF
    private var precaptureTimeoutRunnable: Runnable? = null

    private var activeZoomRunnable: Runnable? = null
    private var focusResetRunnable: Runnable? = null
    private var pendingPinchZoom: Float? = null
    private var pinchFlushScheduled: Boolean = false

    fun setDeviceOrientation(degrees: Int) {
        deviceRotationDegrees = ((degrees % 360) + 360) % 360
    }

    fun updateProConfig(config: ProCaptureConfig) {
        val handler = bgHandler ?: run {
            proConfig = config
            return
        }
        handler.post {
            proConfig = config
            if (lifecycle != DeviceLifecycle.OPEN) return@post
            val session = captureSession ?: return@post
            val builder = previewBuilder ?: return@post
            val chars = currentCharacteristics ?: return@post
            applyQualityControls(builder, chars, isStillCapture = false)
            builder.set(CaptureRequest.CONTROL_AE_LOCK, aeAfLocked)
            try {
                session.setRepeatingRequest(builder.build(), null, handler)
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
            if (lifecycle != DeviceLifecycle.OPEN) return@post
            val session = captureSession ?: return@post
            val builder = previewBuilder ?: return@post
            val clamped = evIndex.coerceIn(evMin, evMax)
            currentEvIndex = clamped
            builder.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, clamped)
            try {
                session.setRepeatingRequest(builder.build(), null, handler)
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
            if (lifecycle != DeviceLifecycle.OPEN) return@post
            val session = captureSession ?: return@post
            val builder = previewBuilder ?: return@post
            val chars = currentCharacteristics ?: return@post
            val activeRect = chars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE) ?: return@post

            val sensorOrientation = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
            val isFront = chars.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_FRONT

            val sx: Float
            val sy: Float
            when (sensorOrientation) {
                90 -> {
                    sx = normY
                    sy = 1f - normX
                }
                270 -> {
                    sx = 1f - normY
                    sy = if (isFront) 1f - normX else normX
                }
                else -> {
                    sx = normX
                    sy = normY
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
                session.setRepeatingRequest(builder.build(), null, handler)
                emitState("LIVE")

                if (!lockAeAf) {
                    val reset = Runnable {
                        if (lifecycle != DeviceLifecycle.OPEN || aeAfLocked) return@Runnable
                        val s = captureSession ?: return@Runnable
                        val b = previewBuilder ?: return@Runnable
                        if (CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE in afModes) {
                            b.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                        }
                        if (maxAfRegions > 0) b.set(CaptureRequest.CONTROL_AF_REGIONS, null)
                        if (maxAeRegions > 0) b.set(CaptureRequest.CONTROL_AE_REGIONS, null)
                        try {
                            s.setRepeatingRequest(b.build(), null, handler)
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
                session.setRepeatingRequest(builder.build(), null, handler)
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

            isCapturing = true
            stillFiredForCurrentShot = false
            pendingGrade = grade
            pendingCubeLut = cubeLut
            pendingFrameStyle = frameStyle
            emitState("CAPTURING")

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
        currentZoom = zoom
        val session = captureSession ?: return
        val builder = previewBuilder ?: return
        val chars = currentCharacteristics ?: return
        applyZoomToRequest(builder, chars, zoom)
        try {
            session.setRepeatingRequest(builder.build(), null, bgHandler)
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
            val stdCaptureSize = jpegSizes.maxByOrNull { it.width.toLong() * it.height.toLong() }
                ?: Size(4080, 3060)
            activeCaptureSize = req.highResSize ?: stdCaptureSize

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
            val reader = ImageReader.newInstance(
                activeCaptureSize.width,
                activeCaptureSize.height,
                ImageFormat.JPEG,
                3
            ).apply {
                setOnImageAvailableListener({ r ->
                    val image = r.acquireLatestImage() ?: return@setOnImageAvailableListener
                    val bytes = try {
                        val buffer = image.planes[0].buffer
                        ByteArray(buffer.remaining()).also { buffer.get(it) }
                    } finally {
                        image.close()
                    }
                    val gradeToApply = pendingGrade
                    val lutToApply = pendingCubeLut
                    val frameToApply = pendingFrameStyle
                    ioExecutor.execute {
                        try {
                            val saved = ColorGradeEngine.gradeAndSave(context, bytes, gradeToApply, lutToApply, frameToApply)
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
                            session.setRepeatingRequest(builder.build(), null, handler)
                            lastSwitchDurationMs = (SystemClock.uptimeMillis() - currentSwitchStartMs).coerceAtLeast(0L)
                            onNewSessionStarted(generation)
                            emitState("LIVE")
                        } catch (e: Exception) {
                            emitState("Preview error: ${e.message}")
                            beginCloseCameraInternal()
                        }
                    }

                    override fun onConfigureFailed(session: CameraCaptureSession) {
                        emitState("Reconfiguring...")
                        beginCloseCameraInternal()
                    }
                }
            )
            camera.createCaptureSession(sessionConfig)
        } catch (e: Exception) {
            emitState("Session error: ${e.message}")
            beginCloseCameraInternal()
        }
    }

    private fun beginCloseCameraInternal() {
        val handler = bgHandler
        focusResetRunnable?.let { handler?.removeCallbacks(it) }
        focusResetRunnable = null
        precaptureTimeoutRunnable?.let { handler?.removeCallbacks(it) }
        precaptureTimeoutRunnable = null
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
                status = status
            )
        )
    }
}

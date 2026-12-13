package com.cineframe.camera.core

import android.Manifest
import android.annotation.SuppressLint
import android.app.ActivityManager
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.ImageFormat
import android.graphics.SurfaceTexture
import android.hardware.Sensor
import android.hardware.SensorManager
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraExtensionCharacteristics
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.ImageReader
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.util.Size
import android.view.Surface
import androidx.core.content.ContextCompat
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.roundToInt

enum class PerformanceTier(val label: String) {
    TIER_1_LEGACY("Tier 1 — Legacy/Budget (2019-era optimized)"),
    TIER_2_MIDRANGE("Tier 2 — Mid-Range (Balanced)"),
    TIER_3_FLAGSHIP("Tier 3 — Flagship (Full Sensor + AI)")
}

data class LensProfile(
    val cameraId: String,
    val facing: String,
    val hardwareLevel: String,
    val maxStandardMp: Double,
    val maxStandardRes: String,
    val maxHighResMp: Double?,
    val maxHighResSize: Size?,
    val highResNeedsMaxPixelMode: Boolean,
    val physicalIds: List<String>,
    val supportedExtensions: List<String>,
    val focalLengthMm: Float?,
    val equiv35mm: Int?,
    val aperture: Float?,
    val zoomLabel: String,
    val isUltraWide: Boolean,
    val supportsDistortionCorrection: Boolean,
    val supportsRaw: Boolean,
    val supportsManualSensor: Boolean
)

data class DeviceProfile(
    val deviceName: String,
    val androidVersion: String,
    val apiLevel: Int,
    val totalRamGb: Double,
    val isLowRamDevice: Boolean,
    val glesVersion: String,
    val tier: PerformanceTier,
    val lenses: List<LensProfile>
)

object DeviceCapabilityProfiler {

    private const val PROBE_TAG = "CineProbe"
    @Volatile
    private var probeLogged = false
    private val verifiedYuvSizes = ConcurrentHashMap<String, Size>()

    fun getVerifiedYuvSize(cameraId: String): Size? = verifiedYuvSizes[cameraId]

    fun profile(context: Context): DeviceProfile {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val memInfo = ActivityManager.MemoryInfo().also { am.getMemoryInfo(it) }
        val totalRamGb = memInfo.totalMem / (1024.0 * 1024.0 * 1024.0)
        val isLowRam = am.isLowRamDevice
        val glesVersion = am.deviceConfigurationInfo.glEsVersion

        val tier = when {
            isLowRam || totalRamGb <= 4.5 || Build.VERSION.SDK_INT < Build.VERSION_CODES.R ->
                PerformanceTier.TIER_1_LEGACY
            totalRamGb >= 7.5 && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S ->
                PerformanceTier.TIER_3_FLAGSHIP
            else ->
                PerformanceTier.TIER_2_MIDRANGE
        }

        val cameraManager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
        val rawLenses = mutableListOf<LensProfile>()

        val shouldLogProbe = !probeLogged
        if (shouldLogProbe) {
            probeLogged = true
            val sensorManager = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
            val hasGyro = sensorManager.getDefaultSensor(Sensor.TYPE_GYROSCOPE) != null
            val hasAccel = sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER) != null
            Log.i(
                PROBE_TAG,
                "=== START device=${Build.MANUFACTURER} ${Build.MODEL} api=${Build.VERSION.SDK_INT} ram=${String.format(Locale.US, "%.2fGB", totalRamGb)} gyro=$hasGyro accel=$hasAccel ==="
            )
        }

        for (id in cameraManager.cameraIdList) {
            try {
                val chars = cameraManager.getCameraCharacteristics(id)
                val facing = when (chars.get(CameraCharacteristics.LENS_FACING)) {
                    CameraCharacteristics.LENS_FACING_BACK -> "BACK"
                    CameraCharacteristics.LENS_FACING_FRONT -> "FRONT"
                    CameraCharacteristics.LENS_FACING_EXTERNAL -> "EXTERNAL"
                    else -> "UNKNOWN"
                }

                val hwLevel = when (chars.get(CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL)) {
                    CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_LEGACY -> "LEGACY"
                    CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_LIMITED -> "LIMITED"
                    CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_FULL -> "FULL"
                    CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_3 -> "LEVEL_3"
                    CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_EXTERNAL -> "EXTERNAL"
                    else -> "UNKNOWN"
                }

                val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
                val maxStdSize = map?.getOutputSizes(ImageFormat.JPEG)
                    ?.maxByOrNull { it.width.toLong() * it.height.toLong() }
                val stdMp = maxStdSize?.toMegapixels() ?: 0.0

                val slowHighRes = map?.getHighResolutionOutputSizes(ImageFormat.JPEG)
                    ?.maxByOrNull { it.width.toLong() * it.height.toLong() }

                var maxPixelModeSize: Size? = null
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    val maxResMap = chars.get(
                        CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP_MAXIMUM_RESOLUTION
                    )
                    val maxResCandidates = buildList {
                        maxResMap?.getOutputSizes(ImageFormat.JPEG)?.let { addAll(it) }
                        maxResMap?.getHighResolutionOutputSizes(ImageFormat.JPEG)?.let { addAll(it) }
                    }
                    maxPixelModeSize = maxResCandidates.maxByOrNull { it.width.toLong() * it.height.toLong() }
                }

                val slowPixels = slowHighRes?.let { it.width.toLong() * it.height.toLong() } ?: 0L
                val maxModePixels = maxPixelModeSize?.let { it.width.toLong() * it.height.toLong() } ?: 0L
                val stdPixels = maxStdSize?.let { it.width.toLong() * it.height.toLong() } ?: 0L

                val bestHighResSize: Size?
                val needsMaxPixelMode: Boolean
                when {
                    maxModePixels > stdPixels && maxModePixels >= slowPixels -> {
                        bestHighResSize = maxPixelModeSize
                        needsMaxPixelMode = true
                    }
                    slowPixels > stdPixels -> {
                        bestHighResSize = slowHighRes
                        needsMaxPixelMode = false
                    }
                    else -> {
                        bestHighResSize = null
                        needsMaxPixelMode = false
                    }
                }

                val extensions = mutableListOf<String>()
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    try {
                        val extChars = cameraManager.getCameraExtensionCharacteristics(id)
                        for (ext in extChars.supportedExtensions) {
                            val name = when (ext) {
                                CameraExtensionCharacteristics.EXTENSION_AUTOMATIC -> "AUTO"
                                CameraExtensionCharacteristics.EXTENSION_HDR -> "HDR"
                                CameraExtensionCharacteristics.EXTENSION_NIGHT -> "NIGHT"
                                CameraExtensionCharacteristics.EXTENSION_BOKEH -> "BOKEH"
                                CameraExtensionCharacteristics.EXTENSION_FACE_RETOUCH -> "RETOUCH"
                                else -> "EXT_$ext"
                            }
                            extensions.add(name)
                        }
                    } catch (_: Exception) {
                    }
                }

                val physicalIds = chars.physicalCameraIds.toList().sorted()
                val focal = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull()
                val sensorSize = chars.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)
                val equiv35 = if (focal != null && sensorSize != null && sensorSize.width > 0f) {
                    (36f * focal / sensorSize.width).roundToInt()
                } else {
                    null
                }
                val aperture = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_APERTURES)?.firstOrNull()

                val distortionModes = chars.get(CameraCharacteristics.DISTORTION_CORRECTION_AVAILABLE_MODES) ?: IntArray(0)
                val supportsDistortion = CameraMetadata.DISTORTION_CORRECTION_MODE_FAST in distortionModes ||
                    CameraMetadata.DISTORTION_CORRECTION_MODE_HIGH_QUALITY in distortionModes

                val caps = chars.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: IntArray(0)
                val supportsRaw = CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_RAW in caps
                val supportsManual = CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR in caps

                if (shouldLogProbe) {
                    logCameraProbe(context, cameraManager, id, facing, hwLevel, chars, maxStdSize)
                }

                rawLenses.add(
                    LensProfile(
                        cameraId = id,
                        facing = facing,
                        hardwareLevel = hwLevel,
                        maxStandardMp = stdMp,
                        maxStandardRes = maxStdSize?.let { "${it.width}x${it.height}" } ?: "N/A",
                        maxHighResMp = bestHighResSize?.toMegapixels(),
                        maxHighResSize = bestHighResSize,
                        highResNeedsMaxPixelMode = needsMaxPixelMode,
                        physicalIds = physicalIds,
                        supportedExtensions = extensions,
                        focalLengthMm = focal,
                        equiv35mm = equiv35,
                        aperture = aperture,
                        zoomLabel = "1x",
                        isUltraWide = false,
                        supportsDistortionCorrection = supportsDistortion,
                        supportsRaw = supportsRaw,
                        supportsManualSensor = supportsManual
                    )
                )
            } catch (e: Exception) {
                if (shouldLogProbe) {
                    Log.w(PROBE_TAG, "cam=$id probe error: ${e.message}")
                }
            }
        }

        if (shouldLogProbe) {
            Log.i(PROBE_TAG, "=== END ===")
        }

        val mainBack = rawLenses.firstOrNull { it.facing == "BACK" }
        val mainEquiv = mainBack?.equiv35mm?.toFloat() ?: 26f
        val lenses = rawLenses.map { lens ->
            if (lens.facing != "BACK" || lens.cameraId == mainBack?.cameraId) {
                lens.copy(zoomLabel = "1x", isUltraWide = false)
            } else {
                val ratio = if (lens.equiv35mm != null && mainEquiv > 0f) {
                    lens.equiv35mm.toFloat() / mainEquiv
                } else {
                    0.6f
                }
                val isUw = ratio < 0.85f
                val label = when {
                    isUw -> String.format(Locale.US, "%.1fx", ratio.coerceIn(0.5f, 0.8f))
                    ratio > 1.5f -> String.format(Locale.US, "%.1fx", ratio)
                    else -> "AUX"
                }
                lens.copy(zoomLabel = label, isUltraWide = isUw)
            }
        }

        return DeviceProfile(
            deviceName = "${Build.MANUFACTURER} ${Build.MODEL}",
            androidVersion = Build.VERSION.RELEASE,
            apiLevel = Build.VERSION.SDK_INT,
            totalRamGb = totalRamGb,
            isLowRamDevice = isLowRam,
            glesVersion = glesVersion,
            tier = tier,
            lenses = lenses
        )
    }

    private fun logCameraProbe(
        context: Context,
        cameraManager: CameraManager,
        id: String,
        facing: String,
        hwLevel: String,
        chars: CameraCharacteristics,
        maxJpegSize: Size?
    ) {
        val caps = chars.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: IntArray(0)
        val hasBurst = CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_BURST_CAPTURE in caps
        val capNames = caps.joinToString(",") { capabilityName(it) }

        val nrModes = (chars.get(CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES) ?: IntArray(0))
            .joinToString(",") { nrModeName(it) }
        val edgeModes = (chars.get(CameraCharacteristics.EDGE_AVAILABLE_EDGE_MODES) ?: IntArray(0))
            .joinToString(",") { edgeModeName(it) }

        val aeRange = chars.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE)
        val aeStep = chars.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP)
        val aeRangeStr = if (aeRange != null) "[${aeRange.lower}..${aeRange.upper}]" else "N/A"
        val aeStepStr = if (aeStep != null) "${aeStep.numerator}/${aeStep.denominator} (${String.format(Locale.US, "%.3f", aeStep.toFloat())})" else "N/A"

        Log.i(PROBE_TAG, "cam=$id facing=$facing hw=$hwLevel BURST_CAPTURE=$hasBurst caps=[$capNames]")
        Log.i(PROBE_TAG, "cam=$id NR=[$nrModes] EDGE=[$edgeModes] AE_RANGE=$aeRangeStr AE_STEP=$aeStepStr")

        val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: return
        val targetRatio = if (maxJpegSize != null && maxJpegSize.height > 0) {
            maxJpegSize.width.toDouble() / maxJpegSize.height.toDouble()
        } else {
            4.0 / 3.0
        }
        val previewSizes = map.getOutputSizes(SurfaceTexture::class.java) ?: emptyArray()
        val previewSize = choosePreviewSize(previewSizes, targetRatio)

        val yuvSizes = (map.getOutputSizes(ImageFormat.YUV_420_888) ?: emptyArray())
            .sortedByDescending { it.width.toLong() * it.height.toLong() }
        val largeYuv = yuvSizes.take(8)

        Log.i(
            PROBE_TAG,
            "cam=$id preview=${previewSize.width}x${previewSize.height} yuvTotal=${yuvSizes.size} testingTop=${largeYuv.size}"
        )

        val supportMap = probeSessionSupport(context, cameraManager, id, previewSize, largeYuv)
        val bestSupportedYuv = largeYuv.firstOrNull { supportMap[it]?.startsWith("true") == true }
        if (bestSupportedYuv != null) {
            verifiedYuvSizes[id] = bestSupportedYuv
        }
        for (s in largeYuv) {
            val minDurMs = map.getOutputMinFrameDuration(ImageFormat.YUV_420_888, s) / 1_000_000.0
            val stallMs = map.getOutputStallDuration(ImageFormat.YUV_420_888, s) / 1_000_000.0
            val supported = supportMap[s] ?: "UNKNOWN"
            Log.i(
                PROBE_TAG,
                String.format(
                    Locale.US,
                    "cam=%s YUV %dx%d (%.1fMP) preview+yuv=%s minDur=%.1fms stall=%.1fms",
                    id, s.width, s.height, s.toMegapixels(), supported, minDurMs, stallMs
                )
            )
        }
    }

    @SuppressLint("MissingPermission")
    private fun probeSessionSupport(
        context: Context,
        cameraManager: CameraManager,
        cameraId: String,
        previewSize: Size,
        yuvSizes: List<Size>
    ): Map<Size, String> {
        val results = LinkedHashMap<Size, String>()
        if (yuvSizes.isEmpty()) return results

        // Path 1: Android 15+ CameraDeviceSetup (no need to open camera)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM) {
            try {
                if (cameraManager.isCameraDeviceSetupSupported(cameraId)) {
                    val setup = cameraManager.getCameraDeviceSetup(cameraId)
                    for (s in yuvSizes) {
                        val outPreview = OutputConfiguration(previewSize, SurfaceTexture::class.java)
                        val outYuv = OutputConfiguration(ImageFormat.YUV_420_888, s)
                        val cfg = SessionConfiguration(
                            SessionConfiguration.SESSION_REGULAR,
                            listOf(outPreview, outYuv)
                        )
                        val ok = try {
                            setup.isSessionConfigurationSupported(cfg)
                        } catch (e: Exception) {
                            results[s] = "ERR(${e.javaClass.simpleName})"
                            continue
                        }
                        results[s] = "$ok(DeviceSetup)"
                    }
                    return results
                }
            } catch (e: Exception) {
                Log.w(PROBE_TAG, "cam=$cameraId DeviceSetup unavailable: ${e.message}")
            }
        }

        // Path 2: Fallback via CameraDevice.isSessionConfigurationSupported (open -> query -> close cleanly)
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            for (s in yuvSizes) results[s] = "NO_PERMISSION"
            return results
        }

        val thread = HandlerThread("CineProbe_$cameraId").apply { start() }
        val handler = Handler(thread.looper)
        val doneLatch = CountDownLatch(1)

        try {
            cameraManager.openCamera(
                cameraId,
                object : CameraDevice.StateCallback() {
                    override fun onOpened(camera: CameraDevice) {
                        try {
                            val st = SurfaceTexture(0).apply {
                                setDefaultBufferSize(previewSize.width, previewSize.height)
                            }
                            val previewSurface = Surface(st)
                            try {
                                for (s in yuvSizes) {
                                    val reader = ImageReader.newInstance(s.width, s.height, ImageFormat.YUV_420_888, 2)
                                    try {
                                        val cfg = SessionConfiguration(
                                            SessionConfiguration.SESSION_REGULAR,
                                            listOf(OutputConfiguration(previewSurface), OutputConfiguration(reader.surface)),
                                            { r -> handler.post(r) },
                                            object : CameraCaptureSession.StateCallback() {
                                                override fun onConfigured(session: CameraCaptureSession) {}
                                                override fun onConfigureFailed(session: CameraCaptureSession) {}
                                            }
                                        )
                                        val ok = camera.isSessionConfigurationSupported(cfg)
                                        results[s] = "$ok(CamDev)"
                                    } catch (e: Exception) {
                                        results[s] = "ERR(${e.javaClass.simpleName})"
                                    } finally {
                                        reader.close()
                                    }
                                }
                            } finally {
                                previewSurface.release()
                                st.release()
                            }
                        } finally {
                            try {
                                camera.close()
                            } catch (_: Exception) {
                                doneLatch.countDown()
                            }
                        }
                    }

                    override fun onClosed(camera: CameraDevice) {
                        doneLatch.countDown()
                    }

                    override fun onDisconnected(camera: CameraDevice) {
                        try { camera.close() } catch (_: Exception) {}
                        doneLatch.countDown()
                    }

                    override fun onError(camera: CameraDevice, error: Int) {
                        Log.w(PROBE_TAG, "cam=$cameraId probe open error=$error")
                        try { camera.close() } catch (_: Exception) {}
                        doneLatch.countDown()
                    }
                },
                handler
            )
            doneLatch.await(2500L, TimeUnit.MILLISECONDS)
        } catch (e: Exception) {
            Log.w(PROBE_TAG, "cam=$cameraId fallback probe failed: ${e.message}")
        } finally {
            thread.quitSafely()
            try { thread.join(300L) } catch (_: InterruptedException) {}
        }

        return results
    }

    private fun choosePreviewSize(sizes: Array<Size>, targetRatio: Double): Size {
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

    private fun capabilityName(cap: Int): String = when (cap) {
        0 -> "BACKWARD_COMPATIBLE"
        1 -> "MANUAL_SENSOR"
        2 -> "MANUAL_POST_PROCESSING"
        3 -> "RAW"
        4 -> "PRIVATE_REPROCESSING"
        5 -> "READ_SENSOR_SETTINGS"
        6 -> "BURST_CAPTURE"
        7 -> "YUV_REPROCESSING"
        8 -> "DEPTH_OUTPUT"
        9 -> "CONSTRAINED_HIGH_SPEED_VIDEO"
        10 -> "MOTION_TRACKING"
        11 -> "LOGICAL_MULTI_CAMERA"
        12 -> "MONOCHROME"
        13 -> "SECURE_IMAGE_DATA"
        14 -> "SYSTEM_CAMERA"
        15 -> "OFFLINE_PROCESSING"
        16 -> "ULTRA_HIGH_RES"
        17 -> "REMOSAIC_REPROCESSING"
        18 -> "DYNAMIC_RANGE_10BIT"
        19 -> "STREAM_USE_CASE"
        20 -> "COLOR_SPACE_PROFILES"
        else -> "CAP_$cap"
    }

    private fun nrModeName(mode: Int): String = when (mode) {
        CameraMetadata.NOISE_REDUCTION_MODE_OFF -> "OFF"
        CameraMetadata.NOISE_REDUCTION_MODE_FAST -> "FAST"
        CameraMetadata.NOISE_REDUCTION_MODE_HIGH_QUALITY -> "HIGH_QUALITY"
        CameraMetadata.NOISE_REDUCTION_MODE_MINIMAL -> "MINIMAL"
        CameraMetadata.NOISE_REDUCTION_MODE_ZERO_SHUTTER_LAG -> "ZSL"
        else -> "NR_$mode"
    }

    private fun edgeModeName(mode: Int): String = when (mode) {
        CameraMetadata.EDGE_MODE_OFF -> "OFF"
        CameraMetadata.EDGE_MODE_FAST -> "FAST"
        CameraMetadata.EDGE_MODE_HIGH_QUALITY -> "HIGH_QUALITY"
        CameraMetadata.EDGE_MODE_ZERO_SHUTTER_LAG -> "ZSL"
        else -> "EDGE_$mode"
    }

    private fun Size.toMegapixels(): Double = (width.toDouble() * height.toDouble()) / 1_000_000.0

    fun formatMp(mp: Double): String = String.format(Locale.US, "%.1f MP", mp)
}

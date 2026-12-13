package com.cineframe.camera

import android.Manifest
import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.SurfaceTexture
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.view.OrientationEventListener
import android.view.Surface
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import com.cineframe.camera.core.ActiveCameraState
import com.cineframe.camera.core.AutoFrameCoach
import com.cineframe.camera.core.AutoShutterState
import com.cineframe.camera.core.Camera2Controller
import com.cineframe.camera.core.CoachMode
import com.cineframe.camera.core.DeviceCapabilityProfiler
import com.cineframe.camera.core.DeviceProfile
import com.cineframe.camera.core.FlickerPreset
import com.cineframe.camera.core.FramingTelemetry
import com.cineframe.camera.core.ProCaptureConfig
import com.cineframe.camera.core.SceneryAnalysis
import com.cineframe.camera.core.SmartSceneryAnalyzer
import com.cineframe.camera.core.WhiteBalancePreset
import com.cineframe.camera.processing.ColorGradeEngine
import com.cineframe.camera.processing.ColorGradeParams
import com.cineframe.camera.processing.CubeLutData
import com.cineframe.camera.processing.CubeLutEngine
import com.cineframe.camera.processing.FrameExportStyle
import com.cineframe.camera.processing.YuvBurstDenoiser
import com.cineframe.camera.render.CameraGLSurfaceView
import com.cineframe.camera.render.RgbHistogram
import com.cineframe.camera.storage.SavedPhoto
import com.cineframe.camera.ui.PostCaptureFrameSheet
import com.cineframe.camera.ui.PostCapturePreviewPill
import kotlinx.coroutines.delay
import java.io.File
import java.io.FileOutputStream
import java.util.Locale
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.roundToInt

private data class LensBarSlot(
    val label: String,
    val cameraId: String,
    val zoom: Float,
    val isUltraWide: Boolean
)

private enum class ProSheetTab(val label: String) {
    CAMERA("CAMERA"),
    COLOR("COLOR")
}

private enum class AspectGuide(val label: String, val ratio: Float?) {
    OFF("NONE", null),
    CINEMA_2_39("2.39:1", 2.39f),
    PORTRAIT_4_5("4:5", 4f / 5f),
    SQUARE_1_1("1:1", 1f)
}

private data class PersistedCameraSettings(
    val lensId: String,
    val lastBackLensId: String,
    val zoom: Float,
    val presetId: String,
    val cubeLutId: String?,
    val coachMode: CoachMode,
    val showGrid: Boolean,
    val aspectGuide: AspectGuide,
    val showHistogram: Boolean,
    val peakingEnabled: Boolean,
    val zebrasEnabled: Boolean,
    val falseColorEnabled: Boolean,
    val evIndex: Int,
    val proConfig: ProCaptureConfig,
    val showLookPicker: Boolean
)

private object CineSettingsStore {
    private const val PREFS = "cineframe_settings_v1"

    fun load(context: Context, defaultLensId: String, defaultBackId: String): PersistedCameraSettings {
        val p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val coach = runCatching {
            CoachMode.valueOf(p.getString("coach_mode", CoachMode.GUIDE.name) ?: CoachMode.GUIDE.name)
        }.getOrDefault(CoachMode.GUIDE)
        val guide = runCatching {
            AspectGuide.valueOf(p.getString("aspect_guide", AspectGuide.OFF.name) ?: AspectGuide.OFF.name)
        }.getOrDefault(AspectGuide.OFF)
        val wb = runCatching {
            WhiteBalancePreset.valueOf(p.getString("wb_preset", WhiteBalancePreset.AUTO.name) ?: WhiteBalancePreset.AUTO.name)
        }.getOrDefault(WhiteBalancePreset.AUTO)
        val flicker = runCatching {
            FlickerPreset.valueOf(p.getString("flicker", FlickerPreset.HZ_50.name) ?: FlickerPreset.HZ_50.name)
        }.getOrDefault(FlickerPreset.HZ_50)

        return PersistedCameraSettings(
            lensId = p.getString("lens_id", defaultLensId) ?: defaultLensId,
            lastBackLensId = p.getString("last_back_lens_id", defaultBackId) ?: defaultBackId,
            zoom = p.getFloat("zoom", 1f).coerceIn(1f, 8f),
            presetId = p.getString("preset_id", ColorGradeEngine.BUILTIN_PRESETS.first().id)
                ?: ColorGradeEngine.BUILTIN_PRESETS.first().id,
            cubeLutId = p.getString("cube_lut_id", null),
            coachMode = coach,
            showGrid = p.getBoolean("show_grid", true),
            aspectGuide = guide,
            showHistogram = p.getBoolean("show_histogram", false),
            peakingEnabled = p.getBoolean("assist_peaking", false),
            zebrasEnabled = p.getBoolean("assist_zebras", false),
            falseColorEnabled = p.getBoolean("assist_false_color", false),
            evIndex = p.getInt("ev_index", 0),
            proConfig = ProCaptureConfig(
                torchOn = false,
                wbPreset = wb,
                wbLocked = p.getBoolean("wb_locked", false),
                flicker = flicker,
                jpegQuality = p.getInt("jpeg_quality", 97).coerceIn(80, 100)
            ),
            showLookPicker = p.getBoolean("show_look_picker", false)
        )
    }

    fun save(context: Context, settings: PersistedCameraSettings) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString("lens_id", settings.lensId)
            .putString("last_back_lens_id", settings.lastBackLensId)
            .putFloat("zoom", settings.zoom)
            .putString("preset_id", settings.presetId)
            .putString("cube_lut_id", settings.cubeLutId)
            .putString("coach_mode", settings.coachMode.name)
            .putBoolean("show_grid", settings.showGrid)
            .putString("aspect_guide", settings.aspectGuide.name)
            .putBoolean("show_histogram", settings.showHistogram)
            .putBoolean("assist_peaking", settings.peakingEnabled)
            .putBoolean("assist_zebras", settings.zebrasEnabled)
            .putBoolean("assist_false_color", settings.falseColorEnabled)
            .putInt("ev_index", settings.evIndex)
            .putString("wb_preset", settings.proConfig.wbPreset.name)
            .putBoolean("wb_locked", settings.proConfig.wbLocked)
            .putString("flicker", settings.proConfig.flicker.name)
            .putInt("jpeg_quality", settings.proConfig.jpegQuality)
            .putBoolean("show_look_picker", settings.showLookPicker)
            .apply()
    }
}

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Log.i("CineJNI", "nativeSelfTest(19, 23)=${YuvBurstDenoiser.nativeSelfTest(19, 23)}")
        setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                CineFrameRoot(activity = this)
            }
        }
    }
}

@Composable
private fun CineFrameRoot(activity: ComponentActivity) {
    val context = LocalContext.current
    val requiredPermissions = remember {
        buildList {
            add(Manifest.permission.CAMERA)
            if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.P) {
                add(Manifest.permission.WRITE_EXTERNAL_STORAGE)
            }
        }.toTypedArray()
    }

    var hasPermissions by remember {
        mutableStateOf(
            requiredPermissions.all {
                ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED
            }
        )
    }

    val launcher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { result ->
        hasPermissions = result.values.all { it }
    }

    LaunchedEffect(Unit) {
        if (!hasPermissions) launcher.launch(requiredPermissions)
    }

    if (!hasPermissions) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color.Black),
            contentAlignment = Alignment.Center
        ) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Text(
                    text = "CINEFRAME",
                    color = Color(0xFFFFB300),
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.Bold,
                    fontSize = 18.sp
                )
                Spacer(modifier = Modifier.height(12.dp))
                Button(
                    onClick = { launcher.launch(requiredPermissions) },
                    modifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp)
                ) {
                    Text("Allow Camera Access")
                }
            }
        }
        return
    }

    val profile = remember { DeviceCapabilityProfiler.profile(context) }
    LiveCameraScreen(activity = activity, profile = profile)
}

@Composable
private fun LiveCameraScreen(
    activity: ComponentActivity,
    profile: DeviceProfile
) {
    val haptics = LocalHapticFeedback.current
    val density = LocalDensity.current
    val configuration = LocalConfiguration.current
    val isLandscape = configuration.orientation == Configuration.ORIENTATION_LANDSCAPE

    val backLenses = remember(profile) { profile.lenses.filter { it.facing == "BACK" } }
    val frontLenses = remember(profile) { profile.lenses.filter { it.facing == "FRONT" } }
    val mainBackLens = remember(backLenses) { backLenses.firstOrNull() }
    val ultraWideLens = remember(backLenses) { backLenses.drop(1).firstOrNull() }

    val defaultLensId = mainBackLens?.cameraId ?: frontLenses.firstOrNull()?.cameraId ?: "0"
    val defaultBackId = mainBackLens?.cameraId ?: defaultLensId
    val defaultFrontId = remember(frontLenses) { frontLenses.firstOrNull()?.cameraId ?: defaultLensId }

    val restored = remember(profile) {
        CineSettingsStore.load(activity, defaultLensId, defaultBackId)
    }

    var presets by remember { mutableStateOf(ColorGradeEngine.loadAllPresets(activity)) }
    var cubeLuts by remember { mutableStateOf(CubeLutEngine.loadSavedLuts(activity)) }
    var activeGrade by remember {
        mutableStateOf(
            presets.firstOrNull { it.id == restored.presetId } ?: presets.first()
        )
    }
    var activeCubeLut by remember {
        mutableStateOf(
            restored.cubeLutId?.let { id -> cubeLuts.firstOrNull { it.id == id } }
        )
    }

    // Auto-Framing Coach State (Default GUIDE so horizon bar renders on first boot)
    var coachMode by remember { mutableStateOf(restored.coachMode) }
    var telemetry by remember { mutableStateOf(FramingTelemetry()) }
    var sceneryAnalysis by remember { mutableStateOf(SceneryAnalysis()) }
    var wasLevel by remember { mutableStateOf(false) }
    val isDebuggable = remember(activity) {
        (activity.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0
    }

    // PRO Sheet & Assists State (hidden by default per SPEC §5.5)
    var showProSheet by remember { mutableStateOf(false) }
    var proTab by remember { mutableStateOf(ProSheetTab.CAMERA) }
    var showLookPicker by remember { mutableStateOf(restored.showLookPicker) }
    var showGrid by remember { mutableStateOf(restored.showGrid) }
    var aspectGuide by remember { mutableStateOf(restored.aspectGuide) }
    var peakingEnabled by remember { mutableStateOf(restored.peakingEnabled) }
    var zebrasEnabled by remember { mutableStateOf(restored.zebrasEnabled) }
    var falseColorEnabled by remember { mutableStateOf(restored.falseColorEnabled) }
    var showHistogram by remember { mutableStateOf(restored.showHistogram) }
    var liveHistogram by remember { mutableStateOf<RgbHistogram?>(null) }
    var liveFps by remember { mutableIntStateOf(0) }
    var proConfig by remember { mutableStateOf(restored.proConfig) }
    var pendingEvRestore by remember { mutableIntStateOf(restored.evIndex) }
    var showProfiler by remember { mutableStateOf(false) }
    var hudHidden by remember { mutableStateOf(false) }

    // Camera State
    val validInitialLensId = remember(profile, restored.lensId) {
        if (profile.lenses.any { it.cameraId == restored.lensId }) restored.lensId else defaultLensId
    }
    val validInitialBackId = remember(backLenses, restored.lastBackLensId) {
        if (backLenses.any { it.cameraId == restored.lastBackLensId }) restored.lastBackLensId else defaultBackId
    }
    var selectedLensId by remember { mutableStateOf(validInitialLensId) }
    var lastBackLensId by remember { mutableStateOf(validInitialBackId) }
    var selectedZoomPreset by remember { mutableFloatStateOf(restored.zoom) }
    var switchGen by remember { mutableIntStateOf(1) }

    var camState by remember { mutableStateOf(ActiveCameraState(cameraId = validInitialLensId, evIndex = restored.evIndex)) }
    var lastSavedPhoto by remember { mutableStateOf<SavedPhoto?>(null) }
    var showPostCapturePill by remember { mutableStateOf(false) }
    var showFrameSheet by remember { mutableStateOf(false) }
    var frameSheetInitialPhoto by remember { mutableStateOf<SavedPhoto?>(null) }
    var toastMessage by remember { mutableStateOf<String?>(null) }
    var shutterFlash by remember { mutableStateOf(false) }
    var focusPoint by remember { mutableStateOf<Offset?>(null) }
    var viewportSize by remember { mutableStateOf(IntSize(1, 1)) }

    var glViewRef by remember { mutableStateOf<CameraGLSurfaceView?>(null) }
    var latestSurfaceTexture by remember { mutableStateOf<SurfaceTexture?>(null) }
    var pinchZoomRef by remember { mutableFloatStateOf(restored.zoom) }
    var isPinching by remember { mutableStateOf(false) }
    var swipeAccumX by remember { mutableFloatStateOf(0f) }

    val activeLens = remember(profile, selectedLensId) {
        profile.lenses.firstOrNull { it.cameraId == selectedLensId }
    }
    val isFront = activeLens?.facing == "FRONT"
    val isOnMainBack = selectedLensId == mainBackLens?.cameraId
    val isOnUltraWide = ultraWideLens != null && selectedLensId == ultraWideLens.cameraId

    val lensSlots = remember(mainBackLens, ultraWideLens) {
        buildList {
            if (ultraWideLens != null) {
                add(LensBarSlot(ultraWideLens.zoomLabel, ultraWideLens.cameraId, 1f, true))
            }
            if (mainBackLens != null) {
                add(LensBarSlot("1x", mainBackLens.cameraId, 1f, false))
                add(LensBarSlot("2x", mainBackLens.cameraId, 2f, false))
                add(LensBarSlot("4x", mainBackLens.cameraId, 4f, false))
            }
        }
    }

    val cubePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            val imported = CubeLutEngine.importCubeFromUri(activity, uri)
            if (imported != null) {
                cubeLuts = CubeLutEngine.loadSavedLuts(activity)
                activeCubeLut = imported
                activeGrade = ColorGradeEngine.BUILTIN_PRESETS.first()
                toastMessage = "Imported .cube LUT: ${imported.name}"
            } else {
                toastMessage = "Invalid .cube LUT file"
            }
        }
    }

    val controller = remember {
        Camera2Controller(
            context = activity,
            onStateChanged = { updated ->
                activity.runOnUiThread { camState = updated }
            },
            onPreviewGeometry = { w, h, orientation ->
                glViewRef?.updatePreviewGeometry(w, h, orientation)
            },
            onNewSessionStarted = { gen ->
                glViewRef?.markNewSessionStarted(gen)
            },
            onPhotoSaved = { saved, lookName ->
                activity.runOnUiThread {
                    lastSavedPhoto = saved
                    showPostCapturePill = true
                    val msTag = if (saved.processingMs > 0) " • ${saved.processingMs}ms" else ""
                    toastMessage = "$lookName$msTag • ${saved.sizeKb} KB"
                }
            },
            onCaptureError = { err ->
                activity.runOnUiThread { toastMessage = err }
            }
        )
    }

    // Apply persisted ProCaptureConfig and EV on camera readiness
    LaunchedEffect(Unit) {
        controller.updateProConfig(proConfig)
    }
    LaunchedEffect(camState.status, camState.cameraId) {
        if (camState.status == "LIVE" && pendingEvRestore != 0) {
            val clampedEv = pendingEvRestore.coerceIn(camState.evMin, camState.evMax)
            if (camState.evIndex != clampedEv) {
                controller.setExposureCompensation(clampedEv)
            }
            pendingEvRestore = 0
        }
    }

    // Persist settings whenever user changes any parameter so state survives rotation & restart
    LaunchedEffect(
        selectedLensId,
        lastBackLensId,
        selectedZoomPreset,
        activeGrade.id,
        activeCubeLut?.id,
        coachMode,
        showGrid,
        aspectGuide,
        showHistogram,
        peakingEnabled,
        zebrasEnabled,
        falseColorEnabled,
        camState.evIndex,
        proConfig,
        showLookPicker
    ) {
        CineSettingsStore.save(
            activity,
            PersistedCameraSettings(
                lensId = selectedLensId,
                lastBackLensId = lastBackLensId,
                zoom = selectedZoomPreset,
                presetId = activeGrade.id,
                cubeLutId = activeCubeLut?.id,
                coachMode = coachMode,
                showGrid = showGrid,
                aspectGuide = aspectGuide,
                showHistogram = showHistogram,
                peakingEnabled = peakingEnabled,
                zebrasEnabled = zebrasEnabled,
                falseColorEnabled = falseColorEnabled,
                evIndex = camState.evIndex,
                proConfig = proConfig,
                showLookPicker = showLookPicker
            )
        )
    }

    val latestGrade by rememberUpdatedState(activeGrade)
    val latestCubeLut by rememberUpdatedState(activeCubeLut)

    val sceneryAnalyzer = remember(activity) {
        SmartSceneryAnalyzer(
            context = activity,
            onAnalysisUpdated = { updated ->
                activity.runOnUiThread { sceneryAnalysis = updated }
            },
            onAutoShutterFire = {
                activity.runOnUiThread {
                    haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                    shutterFlash = true
                    controller.capturePhoto(
                        grade = latestGrade,
                        cubeLut = latestCubeLut,
                        frameStyle = FrameExportStyle.OFF
                    )
                }
            }
        )
    }

    DisposableEffect(sceneryAnalyzer) {
        onDispose { sceneryAnalyzer.release() }
    }

    // Visual-only Horizon Coach + SmartSceneryAnalyzer Lifecycle
    DisposableEffect(activity, coachMode, sceneryAnalyzer) {
        if (coachMode == CoachMode.OFF) {
            sceneryAnalyzer.stop()
            onDispose {}
        } else {
            val coach = AutoFrameCoach(activity) { updated ->
                activity.runOnUiThread { telemetry = updated }
            }
            coach.start()
            sceneryAnalyzer.start()
            onDispose {
                coach.stop()
                sceneryAnalyzer.stop()
            }
        }
    }

    // Subtle haptic snap when phone crosses into dead-level
    LaunchedEffect(telemetry.isLevel, coachMode) {
        if (coachMode != CoachMode.OFF && telemetry.isLevel && !wasLevel) {
            haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
        }
        wasLevel = telemetry.isLevel
    }

    LaunchedEffect(coachMode, sceneryAnalyzer) {
        sceneryAnalyzer.setAutoShutterEnabled(coachMode == CoachMode.AUTO)
    }

    LaunchedEffect(
        focusPoint,
        camState.aeAfLocked,
        camState.isCapturing,
        camState.isMerging,
        camState.status,
        showProSheet,
        showProfiler,
        showFrameSheet,
        sceneryAnalyzer
    ) {
        val isFocusing = focusPoint != null && !camState.aeAfLocked
        val blocked = isFocusing ||
            camState.isCapturing ||
            camState.isMerging ||
            showProSheet ||
            showProfiler ||
            showFrameSheet ||
            camState.status != "LIVE"
        sceneryAnalyzer.setCaptureBlocked(blocked)
    }

    // Sync Window Display Rotation for smooth portrait & landscape camera preview + tap-to-focus
    val displayRotationDeg = remember(configuration, viewportSize) {
        val rot = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            activity.display?.rotation ?: Surface.ROTATION_0
        } else {
            @Suppress("DEPRECATION")
            activity.windowManager.defaultDisplay.rotation
        }
        when (rot) {
            Surface.ROTATION_90 -> 90
            Surface.ROTATION_180 -> 180
            Surface.ROTATION_270 -> 270
            else -> 0
        }
    }
    LaunchedEffect(displayRotationDeg, glViewRef) {
        glViewRef?.setDisplayRotation(displayRotationDeg)
        controller.setDisplayRotation(displayRotationDeg)
    }

    // Push live look & independent preview assists to OpenGL
    LaunchedEffect(
        activeGrade,
        activeCubeLut,
        isOnUltraWide,
        activeLens,
        peakingEnabled,
        zebrasEnabled,
        falseColorEnabled,
        glViewRef
    ) {
        val view = glViewRef ?: return@LaunchedEffect
        val distortionK = if (isOnUltraWide && activeLens?.supportsDistortionCorrection == false) {
            -0.12f
        } else {
            0f
        }
        view.updateVisualState(
            grade = activeGrade,
            cubeLut = activeCubeLut,
            distortionK = distortionK,
            peakingEnabled = peakingEnabled,
            zebrasEnabled = zebrasEnabled,
            falseColorEnabled = falseColorEnabled,
            zebraThreshold = 0.85f,
            peakingR = 1f,
            peakingG = 0.2f,
            peakingB = 0.2f
        )
    }

    // Sync readback, camera facing, live FPS, and graded RGB histogram state to GL renderer
    LaunchedEffect(coachMode, isFront, showHistogram, hudHidden, glViewRef) {
        val view = glViewRef ?: return@LaunchedEffect
        view.setAutoFrameEnabled(coachMode != CoachMode.OFF)
        view.setFrontCamera(isFront)
        val histVisible = showHistogram && !hudHidden
        view.setHistogramEnabled(histVisible)
        if (!histVisible) liveHistogram = null
        view.setOnHistogramListener(
            if (histVisible) { hist -> activity.runOnUiThread { liveHistogram = hist } } else null
        )
        view.setOnFpsListener { fps ->
            activity.runOnUiThread { liveFps = fps }
        }
        view.setOnReadbackFrameListener { frame, onDone ->
            var delegated = false
            try {
                val flag = activity.getExternalFilesDir(null)?.let { File(it, "debug_readback") }
                if (flag != null && flag.exists()) {
                    flag.delete()
                    val outDir = activity.getExternalFilesDir("readback_debug")?.apply { mkdirs() }
                    if (outDir != null) {
                        val ppm = File(outDir, "readback_upright.ppm")
                        FileOutputStream(ppm).use { fos ->
                            fos.write("P6\n${frame.width} ${frame.height}\n255\n".toByteArray(Charsets.US_ASCII))
                            val rgb = ByteArray(frame.width * frame.height * 3)
                            var src = 0
                            var dst = 0
                            while (src + 3 < frame.rgbaBytes.size) {
                                rgb[dst++] = frame.rgbaBytes[src]
                                rgb[dst++] = frame.rgbaBytes[src + 1]
                                rgb[dst++] = frame.rgbaBytes[src + 2]
                                src += 4
                            }
                            fos.write(rgb)
                        }
                        Log.i("CineGL", "saved upright readback ${frame.width}x${frame.height} -> ${ppm.absolutePath}")
                    }
                }
                if (coachMode != CoachMode.OFF) {
                    delegated = true
                    sceneryAnalyzer.analyzeFrame(frame, onDone)
                }
            } finally {
                if (!delegated) {
                    onDone()
                }
            }
        }
    }

    LaunchedEffect(camState.zoomRatio) { pinchZoomRef = camState.zoomRatio }

    LaunchedEffect(toastMessage) {
        if (toastMessage != null) {
            delay(1900L)
            toastMessage = null
        }
    }

    LaunchedEffect(shutterFlash) {
        if (shutterFlash) {
            delay(120L)
            shutterFlash = false
        }
    }

    LaunchedEffect(focusPoint, camState.aeAfLocked) {
        if (focusPoint != null && !camState.aeAfLocked) {
            delay(1100L)
            focusPoint = null
        }
    }

    DisposableEffect(activity) {
        var lastSnapped = -1
        val orientationListener = object : OrientationEventListener(activity) {
            override fun onOrientationChanged(orientation: Int) {
                if (orientation == ORIENTATION_UNKNOWN) return
                val snapped = ((orientation + 45) / 90 * 90) % 360
                if (snapped != lastSnapped) {
                    lastSnapped = snapped
                    controller.setDeviceOrientation(snapped)
                    glViewRef?.setDeviceRotation(snapped)
                }
            }
        }
        if (orientationListener.canDetectOrientation()) orientationListener.enable()
        onDispose { orientationListener.disable() }
    }

    fun applyProConfig(next: ProCaptureConfig) {
        proConfig = next
        controller.updateProConfig(next)
    }

    fun requestCameraChange(targetId: String, targetZoom: Float = 1f) {
        val needsHardwareSwitch = targetId != selectedLensId
        selectedLensId = targetId
        selectedZoomPreset = targetZoom
        isPinching = false
        focusPoint = null
        sceneryAnalyzer.resetSceneHistory()
        if (backLenses.any { it.cameraId == targetId }) lastBackLensId = targetId

        if (latestSurfaceTexture == null) return
        val nextGen = ++switchGen
        if (needsHardwareSwitch) glViewRef?.beginLensTransition(nextGen)
        controller.switchCamera(
            cameraId = targetId,
            initialZoom = targetZoom,
            highResSize = null,
            needsMaxPixelMode = false,
            generation = nextGen
        )
    }

    DisposableEffect(activity) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> glViewRef?.onResume()
                Lifecycle.Event.ON_PAUSE -> {
                    controller.stop()
                    glViewRef?.onPause()
                }
                else -> {}
            }
        }
        activity.lifecycle.addObserver(observer)
        onDispose {
            activity.lifecycle.removeObserver(observer)
            controller.stop()
        }
    }

    val selectedSlotIndex = remember(lensSlots, selectedLensId, selectedZoomPreset) {
        val exact = lensSlots.indexOfFirst { it.cameraId == selectedLensId && abs(it.zoom - selectedZoomPreset) < 0.25f }
        if (exact >= 0) exact else lensSlots.indexOfFirst { it.cameraId == selectedLensId }.coerceAtLeast(0)
    }

    val evValue = camState.evIndex * camState.evStep
    val evDisplay = if (camState.evIndex == 0) "0.0" else String.format(Locale.US, "%+.1f", evValue)
    val activeLookName = activeCubeLut?.name ?: activeGrade.name

    val badgeAlpha by animateFloatAsState(
        targetValue = if (isPinching || camState.zoomRatio > 1.05f) 1f else 0f,
        animationSpec = tween(durationMillis = 160),
        label = "zoomBadgeAlpha"
    )
    val shutterScale by animateFloatAsState(
        targetValue = if (shutterFlash || camState.isCapturing) 0.86f else 1f,
        animationSpec = spring(dampingRatio = 0.65f, stiffness = 500f),
        label = "shutterScale"
    )

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black)
            .onSizeChanged { viewportSize = it }
    ) {
        // Fullscreen Graded OpenGL ES 3.2 Preview
        AndroidView(
            modifier = Modifier
                .fillMaxSize()
                .pointerInput(Unit) {
                    detectTapGestures(
                        onTap = { offset ->
                            if (showProSheet) {
                                showProSheet = false
                                return@detectTapGestures
                            }
                            val w = viewportSize.width.coerceAtLeast(1).toFloat()
                            val h = viewportSize.height.coerceAtLeast(1).toFloat()
                            focusPoint = offset
                            controller.tapToFocus(
                                (offset.x / w).coerceIn(0f, 1f),
                                (offset.y / h).coerceIn(0f, 1f),
                                lockAeAf = false
                            )
                        },
                        onLongPress = { offset ->
                            haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                            val w = viewportSize.width.coerceAtLeast(1).toFloat()
                            val h = viewportSize.height.coerceAtLeast(1).toFloat()
                            focusPoint = offset
                            controller.tapToFocus(
                                (offset.x / w).coerceIn(0f, 1f),
                                (offset.y / h).coerceIn(0f, 1f),
                                lockAeAf = true
                            )
                            toastMessage = "AE/AF LOCKED"
                        }
                    )
                }
                .pointerInput(isOnMainBack, camState.maxZoom) {
                    detectTransformGestures { _, pan, zoomChange, _ ->
                        if (isOnMainBack && abs(zoomChange - 1f) > 0.008f) {
                            isPinching = true
                            swipeAccumX = 0f
                            val next = (pinchZoomRef * zoomChange).coerceIn(1f, camState.maxZoom)
                            pinchZoomRef = next
                            selectedZoomPreset = next
                            controller.setZoomImmediate(next)
                        } else if (abs(zoomChange - 1f) <= 0.002f && abs(pan.x) > abs(pan.y) * 1.4f) {
                            swipeAccumX += pan.x
                            if (abs(swipeAccumX) > 150f) {
                                swipeAccumX = 0f
                                hudHidden = !hudHidden
                                haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                toastMessage = if (hudHidden) "Clean Viewfinder (swipe back)" else "Controls Restored"
                            }
                        }
                    }
                },
            factory = { ctx ->
                CameraGLSurfaceView(ctx) { st ->
                    latestSurfaceTexture = st
                    val gen = ++switchGen
                    controller.start(st, selectedLensId, selectedZoomPreset, null, false, gen)
                }.also { glViewRef = it }
            }
        )

        // Thirds Grid + Aspect Guides (2.39:1, 4:5, 1:1) + Visual-Only Horizon Bar
        FramingCoachOverlay(
            showGrid = showGrid,
            aspectGuide = aspectGuide,
            coachMode = coachMode,
            telemetry = telemetry,
            modifier = Modifier.fillMaxSize()
        )

        // Focus / AE-AF Lock Reticle
        focusPoint?.let { pt ->
            val halfPx = with(density) { 34.dp.toPx() }
            val reticleColor = if (camState.aeAfLocked) Color(0xFFFF3B30) else Color(0xFFFFB300)
            Box(
                modifier = Modifier
                    .offset {
                        IntOffset(
                            (pt.x - halfPx).roundToInt(),
                            (pt.y - halfPx).roundToInt()
                        )
                    }
                    .size(68.dp)
                    .border(if (camState.aeAfLocked) 2.dp else 1.5.dp, reticleColor, RoundedCornerShape(8.dp)),
                contentAlignment = Alignment.BottomCenter
            ) {
                if (camState.aeAfLocked) {
                    Text(
                        text = "LOCK",
                        color = Color.Black,
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.Bold,
                        fontSize = 8.sp,
                        modifier = Modifier
                            .background(reticleColor, RoundedCornerShape(3.dp))
                            .padding(horizontal = 4.dp, vertical = 1.dp)
                    )
                }
            }
        }

        // Shutter Flash (immediate blackout + border pulse on tap)
        AnimatedVisibility(
            visible = shutterFlash,
            enter = fadeIn(tween(20)),
            exit = fadeOut(tween(130))
        ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color(0xAA000000))
                    .border(2.dp, Color(0xCCFFFFFF))
            )
        }

        // Toast Pill
        AnimatedVisibility(
            visible = toastMessage != null,
            enter = fadeIn(tween(120)),
            exit = fadeOut(tween(220)),
            modifier = Modifier
                .align(Alignment.TopCenter)
                .statusBarsPadding()
                .padding(top = if (hudHidden) 14.dp else 64.dp)
        ) {
            Surface(
                color = Color(0xCC121216),
                shape = RoundedCornerShape(20.dp)
            ) {
                Text(
                    text = toastMessage ?: "",
                    color = Color(0xFFFFB300),
                    fontFamily = FontFamily.Monospace,
                    fontSize = 11.sp,
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 6.dp)
                )
            }
        }

        // Clean Minimal HUD (Swipe Left/Right to Hide)
        AnimatedVisibility(
            visible = !hudHidden,
            enter = fadeIn(tween(140)),
            exit = fadeOut(tween(140)),
            modifier = Modifier.fillMaxSize()
        ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .displayCutoutPadding()
            ) {
                // Single Compact Top Status Pill: FPS • EV • LUT • Auto-Frame Toggle (SPEC §5.5)
                Surface(
                    color = Color(0xC80D0D12),
                    shape = RoundedCornerShape(24.dp),
                    modifier = Modifier
                        .align(Alignment.TopCenter)
                        .statusBarsPadding()
                        .padding(top = 10.dp, start = 12.dp, end = 12.dp)
                        .heightIn(min = 48.dp)
                        .border(1.dp, Color(0x33FFFFFF), RoundedCornerShape(24.dp))
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text(
                            text = if (liveFps > 0) "$liveFps FPS" else "-- FPS",
                            color = Color(0xFFD0D0DC),
                            fontFamily = FontFamily.Monospace,
                            fontWeight = FontWeight.Bold,
                            fontSize = 10.sp
                        )

                        Text(
                            text = "•",
                            color = Color(0x55FFFFFF),
                            fontFamily = FontFamily.Monospace,
                            fontSize = 10.sp
                        )

                        Box(
                            modifier = Modifier
                                .sizeIn(minWidth = 48.dp, minHeight = 48.dp)
                                .clip(RoundedCornerShape(14.dp))
                                .clickable {
                                    haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    proTab = ProSheetTab.CAMERA
                                    showProSheet = true
                                },
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = "EV $evDisplay",
                                color = if (camState.evIndex == 0) Color.White else Color(0xFFFFB300),
                                fontFamily = FontFamily.Monospace,
                                fontWeight = FontWeight.Bold,
                                fontSize = 10.sp
                            )
                        }

                        Text(
                            text = "•",
                            color = Color(0x55FFFFFF),
                            fontFamily = FontFamily.Monospace,
                            fontSize = 10.sp
                        )

                        Box(
                            modifier = Modifier
                                .sizeIn(minWidth = 48.dp, minHeight = 48.dp)
                                .clip(RoundedCornerShape(14.dp))
                                .clickable {
                                    haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    showLookPicker = !showLookPicker
                                },
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = activeLookName.take(8),
                                color = if (!activeGrade.isIdentity() || activeCubeLut != null) Color(0xFFFFB300) else Color.White,
                                fontFamily = FontFamily.Monospace,
                                fontWeight = FontWeight.Bold,
                                fontSize = 10.sp
                            )
                        }

                        val afBg = when (coachMode) {
                            CoachMode.OFF -> Color(0xFF1A1A22)
                            CoachMode.GUIDE -> Color(0xFF1F2B22)
                            CoachMode.AUTO -> Color(0xFF4ADE80)
                        }
                        val afFg = when (coachMode) {
                            CoachMode.OFF -> Color(0xFFB0B0B8)
                            CoachMode.GUIDE -> Color(0xFF4ADE80)
                            CoachMode.AUTO -> Color.Black
                        }
                        Surface(
                            color = afBg,
                            shape = RoundedCornerShape(16.dp),
                            modifier = Modifier
                                .sizeIn(minWidth = 48.dp, minHeight = 48.dp)
                                .border(
                                    1.dp,
                                    if (coachMode == CoachMode.OFF) Color(0x33FFFFFF) else Color(0xFF4ADE80),
                                    RoundedCornerShape(16.dp)
                                )
                                .clickable {
                                    haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    val vals = CoachMode.entries
                                    coachMode = vals[(vals.indexOf(coachMode) + 1) % vals.size]
                                    toastMessage = when (coachMode) {
                                        CoachMode.OFF -> "Auto-Frame OFF"
                                        CoachMode.GUIDE -> "Auto-Frame Coach ON"
                                        CoachMode.AUTO -> "AUTO SHOT: Score >=70 & hold 1.5s"
                                    }
                                }
                        ) {
                            Box(
                                modifier = Modifier.padding(horizontal = 10.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                Text(
                                    text = when (coachMode) {
                                        CoachMode.OFF -> "AF OFF"
                                        CoachMode.GUIDE -> "COACH"
                                        CoachMode.AUTO -> "AUTO"
                                    },
                                    color = afFg,
                                    fontFamily = FontFamily.Monospace,
                                    fontWeight = FontWeight.Bold,
                                    fontSize = 10.sp
                                )
                            }
                        }
                    }
                }

                // Post-Capture Preview Pill (non-blocking; tap opens PostCaptureFrameSheet)
                if (showPostCapturePill && lastSavedPhoto != null && !showFrameSheet) {
                    PostCapturePreviewPill(
                        photo = lastSavedPhoto!!,
                        onOpenSheet = {
                            frameSheetInitialPhoto = lastSavedPhoto
                            showFrameSheet = true
                        },
                        onDismiss = { showPostCapturePill = false },
                        modifier = Modifier
                            .align(Alignment.TopStart)
                            .statusBarsPadding()
                            .padding(top = 66.dp, start = 14.dp)
                    )
                }

                // Live Graded Preview RGB Histogram (only while visible)
                if (showHistogram && liveHistogram != null) {
                    RgbHistogramOverlay(
                        histogram = liveHistogram!!,
                        modifier = Modifier
                            .align(Alignment.TopEnd)
                            .statusBarsPadding()
                            .padding(top = 66.dp, end = 14.dp)
                    )
                }

                // Bottom Controls Stack
                Column(
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .fillMaxWidth()
                        .navigationBarsPadding()
                        .padding(bottom = if (isLandscape) 8.dp else 14.dp, start = 14.dp, end = 14.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    // Live SmartSceneryAnalyzer Hint + 0-100 Score Pill
                    if (coachMode != CoachMode.OFF && !showProSheet) {
                        val arming = sceneryAnalysis.state == AutoShutterState.ARMING && sceneryAnalysis.isSteady
                        val highScore = sceneryAnalysis.totalScore >= 70 && !sceneryAnalysis.hasCutFace
                        val ready = arming || (highScore && sceneryAnalysis.isSteady)
                        val hintText = when {
                            sceneryAnalysis.hint.isNotEmpty() -> sceneryAnalysis.hint
                            highScore -> if (sceneryAnalysis.isSteady) "Ready" else "Hold steady"
                            telemetry.hint.isNotEmpty() -> telemetry.hint
                            else -> "Scanning..."
                        }
                        val b = sceneryAnalysis.breakdown
                        val debugTag = if (isDebuggable) {
                            val scenePart = if (sceneryAnalysis.sceneLabel.isNotEmpty()) {
                                " ${sceneryAnalysis.sceneLabel.take(10)}"
                            } else ""
                            val sensorTag = if (sceneryAnalysis.usesGyroscope) "G" else "A"
                            "  [${sceneryAnalysis.totalScore} C${b.composition} S${b.sharpness} E${b.exposure} L${b.level} $sensorTag$scenePart]"
                        } else {
                            "  ${sceneryAnalysis.totalScore}"
                        }
                        Surface(
                            color = if (ready) Color(0xCC122818) else Color(0xBB101014),
                            shape = RoundedCornerShape(14.dp),
                            modifier = Modifier
                                .padding(bottom = 6.dp)
                                .border(
                                    1.dp,
                                    if (ready) Color(0xFF4ADE80) else Color(0x44FFFFFF),
                                    RoundedCornerShape(14.dp)
                                )
                        ) {
                            Text(
                                text = "$hintText$debugTag",
                                color = if (ready) Color(0xFF4ADE80) else Color(0xFFFFB300),
                                fontFamily = FontFamily.Monospace,
                                fontWeight = FontWeight.Bold,
                                fontSize = 10.sp,
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp)
                            )
                        }
                    }

                    // PRO Sheet (hidden by default; scrollable for portrait & landscape)
                    AnimatedVisibility(visible = showProSheet) {
                        Surface(
                            color = Color(0xEC101014),
                            shape = RoundedCornerShape(18.dp),
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(bottom = 8.dp)
                                .border(1.dp, Color(0x33FFFFFF), RoundedCornerShape(18.dp))
                        ) {
                            Column(
                                modifier = Modifier
                                    .heightIn(max = if (isLandscape) 220.dp else 360.dp)
                                    .verticalScroll(rememberScrollState())
                                    .padding(horizontal = 14.dp, vertical = 10.dp)
                            ) {
                                // Tab Header: CAMERA | COLOR + Reset / Save / HW INFO
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                        ProSheetTab.entries.forEach { tab ->
                                            MiniControlChip(
                                                text = tab.label,
                                                active = proTab == tab,
                                                onClick = { proTab = tab }
                                            )
                                        }
                                    }

                                    if (proTab == ProSheetTab.COLOR) {
                                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                            MiniControlChip(
                                                text = "RESET",
                                                active = false,
                                                onClick = {
                                                    activeCubeLut = null
                                                    activeGrade = ColorGradeEngine.BUILTIN_PRESETS.first()
                                                    toastMessage = "Reset to NATURAL"
                                                }
                                            )
                                            MiniControlChip(
                                                text = "+ SAVE",
                                                active = true,
                                                onClick = {
                                                    haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                                                    val updated = ColorGradeEngine.saveCustomPreset(activity, activeGrade)
                                                    presets = updated
                                                    activeCubeLut = null
                                                    activeGrade = updated.last()
                                                    toastMessage = "Saved ${activeGrade.name}"
                                                }
                                            )
                                        }
                                    } else {
                                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                            MiniControlChip(
                                                text = "HW",
                                                active = false,
                                                onClick = { showProfiler = true }
                                            )
                                            MiniControlChip(
                                                text = "CLOSE",
                                                active = false,
                                                onClick = { showProSheet = false }
                                            )
                                        }
                                    }
                                }

                                Spacer(modifier = Modifier.height(8.dp))

                                if (proTab == ProSheetTab.COLOR) {
                                    GradeSliderRow("CONTRAST", activeGrade.contrast, 0.75f..1.35f, String.format(Locale.US, "%.2f", activeGrade.contrast)) {
                                        activeGrade = activeGrade.copy(contrast = it)
                                    }
                                    GradeSliderRow("SATURATE", activeGrade.saturation, 0.0f..1.50f, String.format(Locale.US, "%.2f", activeGrade.saturation)) {
                                        activeGrade = activeGrade.copy(saturation = it)
                                    }
                                    GradeSliderRow("WARMTH", activeGrade.warmth, -0.25f..0.25f, String.format(Locale.US, "%+.2f", activeGrade.warmth)) {
                                        activeGrade = activeGrade.copy(warmth = it)
                                    }
                                    GradeSliderRow("FADE", activeGrade.shadowLift, -0.05f..0.12f, String.format(Locale.US, "%+.2f", activeGrade.shadowLift)) {
                                        activeGrade = activeGrade.copy(shadowLift = it)
                                    }
                                    GradeSliderRow("VIGNETTE", activeGrade.vignette, 0.0f..0.55f, String.format(Locale.US, "%.2f", activeGrade.vignette)) {
                                        activeGrade = activeGrade.copy(vignette = it)
                                    }
                                } else {
                                    // Exposure (EV) Slider + 0 reset
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        modifier = Modifier.fillMaxWidth()
                                    ) {
                                        Text(
                                            text = "EV $evDisplay",
                                            color = Color(0xFFFFB300),
                                            fontFamily = FontFamily.Monospace,
                                            fontWeight = FontWeight.Bold,
                                            fontSize = 10.sp,
                                            modifier = Modifier.width(64.dp)
                                        )
                                        Slider(
                                            value = camState.evIndex.toFloat(),
                                            onValueChange = { controller.setExposureCompensation(it.roundToInt()) },
                                            valueRange = camState.evMin.toFloat()..camState.evMax.toFloat(),
                                            colors = SliderDefaults.colors(
                                                thumbColor = Color(0xFFFFB300),
                                                activeTrackColor = Color(0xFFFFB300),
                                                inactiveTrackColor = Color(0x44FFFFFF)
                                            ),
                                            modifier = Modifier.weight(1f)
                                        )
                                        MiniControlChip(
                                            text = "0 EV",
                                            active = camState.evIndex == 0,
                                            onClick = { controller.setExposureCompensation(0) }
                                        )
                                    }

                                    // JPEG Quality Slider (default 97, no bitrate since photo-only)
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        modifier = Modifier.fillMaxWidth()
                                    ) {
                                        Text(
                                            text = "JPG ${proConfig.jpegQuality}%",
                                            color = Color(0xFFFFB300),
                                            fontFamily = FontFamily.Monospace,
                                            fontWeight = FontWeight.Bold,
                                            fontSize = 10.sp,
                                            modifier = Modifier.width(64.dp)
                                        )
                                        Slider(
                                            value = proConfig.jpegQuality.toFloat(),
                                            onValueChange = { q ->
                                                applyProConfig(proConfig.copy(jpegQuality = q.roundToInt().coerceIn(80, 100)))
                                            },
                                            valueRange = 80f..100f,
                                            colors = SliderDefaults.colors(
                                                thumbColor = Color(0xFFFFB300),
                                                activeTrackColor = Color(0xFFFFB300),
                                                inactiveTrackColor = Color(0x44FFFFFF)
                                            ),
                                            modifier = Modifier.weight(1f)
                                        )
                                        MiniControlChip(
                                            text = "97%",
                                            active = proConfig.jpegQuality == 97,
                                            onClick = { applyProConfig(proConfig.copy(jpegQuality = 97)) }
                                        )
                                    }

                                    Spacer(modifier = Modifier.height(6.dp))

                                    // Independent Assist Toggles + Live Histogram
                                    LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                        item {
                                            MiniControlChip(
                                                text = "ZEBRA",
                                                active = zebrasEnabled,
                                                onClick = { zebrasEnabled = !zebrasEnabled }
                                            )
                                        }
                                        item {
                                            MiniControlChip(
                                                text = "PEAK",
                                                active = peakingEnabled,
                                                onClick = { peakingEnabled = !peakingEnabled }
                                            )
                                        }
                                        item {
                                            MiniControlChip(
                                                text = "FALSE CLR",
                                                active = falseColorEnabled,
                                                onClick = { falseColorEnabled = !falseColorEnabled }
                                            )
                                        }
                                        item {
                                            MiniControlChip(
                                                text = "HIST",
                                                active = showHistogram,
                                                onClick = { showHistogram = !showHistogram }
                                            )
                                        }
                                    }

                                    Spacer(modifier = Modifier.height(6.dp))

                                    // Guides: 2.39:1, 4:5, 1:1, 3x3 Grid
                                    LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                        item {
                                            MiniControlChip(
                                                text = "3x3 GRID",
                                                active = showGrid,
                                                onClick = { showGrid = !showGrid }
                                            )
                                        }
                                        items(AspectGuide.entries.filter { it != AspectGuide.OFF }) { g ->
                                            MiniControlChip(
                                                text = g.label,
                                                active = aspectGuide == g,
                                                onClick = {
                                                    aspectGuide = if (aspectGuide == g) AspectGuide.OFF else g
                                                }
                                            )
                                        }
                                    }

                                    Spacer(modifier = Modifier.height(6.dp))

                                    // AE/AF Lock + Torch + WB Lock + Flicker
                                    LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                        item {
                                            MiniControlChip(
                                                text = if (camState.aeAfLocked) "AE/AF LOCKED" else "AE/AF LOCK",
                                                active = camState.aeAfLocked,
                                                onClick = {
                                                    val nextLock = !camState.aeAfLocked
                                                    controller.setAeAfLocked(nextLock)
                                                    toastMessage = if (nextLock) "AE/AF LOCKED" else "AE/AF UNLOCKED"
                                                }
                                            )
                                        }
                                        if (!isFront) {
                                            item {
                                                MiniControlChip(
                                                    text = if (proConfig.torchOn) "TORCH ON" else "TORCH",
                                                    active = proConfig.torchOn,
                                                    onClick = { applyProConfig(proConfig.copy(torchOn = !proConfig.torchOn)) }
                                                )
                                            }
                                        }
                                        item {
                                            MiniControlChip(
                                                text = if (proConfig.wbLocked) "WB LOCK" else "WB AUTO",
                                                active = proConfig.wbLocked,
                                                onClick = { applyProConfig(proConfig.copy(wbLocked = !proConfig.wbLocked)) }
                                            )
                                        }
                                        items(FlickerPreset.entries) { f ->
                                            MiniControlChip(
                                                text = f.label,
                                                active = proConfig.flicker == f,
                                                onClick = { applyProConfig(proConfig.copy(flicker = f)) }
                                            )
                                        }
                                    }

                                    Spacer(modifier = Modifier.height(6.dp))

                                    // White Balance Presets
                                    LazyRow(
                                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        item {
                                            Text(
                                                text = "WB",
                                                color = Color(0xFF9E9EA8),
                                                fontFamily = FontFamily.Monospace,
                                                fontSize = 10.sp,
                                                modifier = Modifier.padding(end = 2.dp)
                                            )
                                        }
                                        items(WhiteBalancePreset.entries) { wb ->
                                            MiniControlChip(
                                                text = wb.label,
                                                active = proConfig.wbPreset == wb,
                                                onClick = { applyProConfig(proConfig.copy(wbPreset = wb)) }
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }

                    // Film Looks & Imported .CUBE Strip (toggleable via LOOK button or LUT chip)
                    AnimatedVisibility(visible = showLookPicker) {
                        LazyRow(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            contentPadding = PaddingValues(horizontal = 4.dp),
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(bottom = 8.dp)
                        ) {
                            items(presets, key = { it.id }) { preset ->
                                val isSelected = activeCubeLut == null && activeGrade.id == preset.id
                                Surface(
                                    color = if (isSelected) Color(0xFFFFB300) else Color(0xAA14141A),
                                    shape = RoundedCornerShape(14.dp),
                                    modifier = Modifier
                                        .sizeIn(minWidth = 48.dp, minHeight = 48.dp)
                                        .border(
                                            1.dp,
                                            if (isSelected) Color(0xFFFFB300) else Color(0x33FFFFFF),
                                            RoundedCornerShape(14.dp)
                                        )
                                        .clickable {
                                            haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                            activeCubeLut = null
                                            activeGrade = preset
                                        }
                                ) {
                                    Box(
                                        modifier = Modifier.padding(horizontal = 12.dp),
                                        contentAlignment = Alignment.Center
                                    ) {
                                        Text(
                                            text = preset.name,
                                            color = if (isSelected) Color.Black else Color.White,
                                            fontFamily = FontFamily.Monospace,
                                            fontWeight = FontWeight.Bold,
                                            fontSize = 10.sp
                                        )
                                    }
                                }
                            }
                            items(cubeLuts, key = { it.id }) { lut ->
                                val isSelected = activeCubeLut?.id == lut.id
                                Surface(
                                    color = if (isSelected) Color(0xFF4ADE80) else Color(0xAA141E18),
                                    shape = RoundedCornerShape(14.dp),
                                    modifier = Modifier
                                        .sizeIn(minWidth = 48.dp, minHeight = 48.dp)
                                        .border(
                                            1.dp,
                                            if (isSelected) Color(0xFF4ADE80) else Color(0x554ADE80),
                                            RoundedCornerShape(14.dp)
                                        )
                                        .clickable {
                                            haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                            activeCubeLut = lut
                                        }
                                ) {
                                    Box(
                                        modifier = Modifier.padding(horizontal = 12.dp),
                                        contentAlignment = Alignment.Center
                                    ) {
                                        Text(
                                            text = "3D ${lut.name}",
                                            color = if (isSelected) Color.Black else Color(0xFF4ADE80),
                                            fontFamily = FontFamily.Monospace,
                                            fontWeight = FontWeight.Bold,
                                            fontSize = 10.sp
                                        )
                                    }
                                }
                            }
                            item(key = "import_cube_btn") {
                                Surface(
                                    color = Color(0xAA181822),
                                    shape = RoundedCornerShape(14.dp),
                                    modifier = Modifier
                                        .sizeIn(minWidth = 48.dp, minHeight = 48.dp)
                                        .border(1.dp, Color(0x88FFB300), RoundedCornerShape(14.dp))
                                        .clickable {
                                            haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                            cubePicker.launch(arrayOf("*/*"))
                                        }
                                ) {
                                    Box(
                                        modifier = Modifier.padding(horizontal = 12.dp),
                                        contentAlignment = Alignment.Center
                                    ) {
                                        Text(
                                            text = "+ .CUBE",
                                            color = Color(0xFFFFB300),
                                            fontFamily = FontFamily.Monospace,
                                            fontWeight = FontWeight.Bold,
                                            fontSize = 10.sp
                                        )
                                    }
                                }
                            }
                        }
                    }

                    // Fixed-height live pinch zoom readout
                    Box(
                        modifier = Modifier
                            .height(20.dp)
                            .alpha(badgeAlpha),
                        contentAlignment = Alignment.Center
                    ) {
                        Surface(
                            color = Color(0xAA121216),
                            shape = RoundedCornerShape(12.dp)
                        ) {
                            Text(
                                text = String.format(Locale.US, "%.1fx", camState.zoomRatio),
                                color = Color(0xFFFFB300),
                                fontFamily = FontFamily.Monospace,
                                fontWeight = FontWeight.Bold,
                                fontSize = 11.sp,
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 1.dp)
                            )
                        }
                    }

                    Spacer(modifier = Modifier.height(4.dp))

                    // Lens Selector above the Shutter (all >=48dp touch targets)
                    if (!isFront && lensSlots.isNotEmpty()) {
                        SlidingLensBar(
                            slots = lensSlots,
                            selectedIndex = selectedSlotIndex,
                            onSelect = { slot ->
                                haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                requestCameraChange(slot.cameraId, slot.zoom)
                            }
                        )
                    }

                    Spacer(modifier = Modifier.height(10.dp))

                    // Bottom Action Row: Gallery(VIEW) • LOOK • SHUTTER(with 1.5s arc) • FLIP • PRO
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceEvenly,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        // Gallery / VIEW button (>=48dp)
                        Box(
                            modifier = Modifier
                                .size(50.dp)
                                .clip(CircleShape)
                                .background(Color(0xAA18181E))
                                .border(
                                    1.5.dp,
                                    if (lastSavedPhoto != null) Color(0xFFFFB300) else Color(0x55FFFFFF),
                                    CircleShape
                                )
                                .clickable {
                                    frameSheetInitialPhoto = lastSavedPhoto
                                    showFrameSheet = true
                                },
                            contentAlignment = Alignment.Center
                        ) {
                            if (camState.isMerging) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(22.dp),
                                    color = Color(0xFFFFB300),
                                    strokeWidth = 2.dp
                                )
                            } else {
                                Text(
                                    text = if (lastSavedPhoto != null) "VIEW" else "PIC",
                                    color = if (lastSavedPhoto != null) Color(0xFFFFB300) else Color(0xFFD0D0DA),
                                    fontFamily = FontFamily.Monospace,
                                    fontWeight = FontWeight.Bold,
                                    fontSize = 10.sp
                                )
                            }
                        }

                        // Look Picker toggle (>=48dp)
                        Box(
                            modifier = Modifier
                                .size(50.dp)
                                .clip(CircleShape)
                                .background(if (showLookPicker) Color(0xFFFFB300) else Color(0xAA18181E))
                                .border(
                                    1.5.dp,
                                    if (showLookPicker || !activeGrade.isIdentity() || activeCubeLut != null) Color(0xFFFFB300) else Color(0x55FFFFFF),
                                    CircleShape
                                )
                                .clickable {
                                    haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    showLookPicker = !showLookPicker
                                },
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = "LOOK",
                                color = if (showLookPicker) Color.Black else Color.White,
                                fontFamily = FontFamily.Monospace,
                                fontWeight = FontWeight.Bold,
                                fontSize = 10.sp
                            )
                        }

                        // Main Shutter Button with 1.5s Auto-Shutter Ring
                        val shutterRingColor = when {
                            camState.isCapturing -> Color(0xFFFFB300)
                            coachMode == CoachMode.AUTO -> Color(0xFF4ADE80)
                            !activeGrade.isIdentity() || activeCubeLut != null -> Color(0xFFFFB300)
                            else -> Color.White
                        }
                        Box(
                            modifier = Modifier
                                .size(86.dp)
                                .scale(shutterScale),
                            contentAlignment = Alignment.Center
                        ) {
                            if (coachMode == CoachMode.AUTO && sceneryAnalysis.armProgress > 0.01f) {
                                Canvas(modifier = Modifier.fillMaxSize()) {
                                    drawArc(
                                        color = Color(0x334ADE80),
                                        startAngle = 0f,
                                        sweepAngle = 360f,
                                        useCenter = false,
                                        style = Stroke(width = 4.dp.toPx(), cap = StrokeCap.Round)
                                    )
                                    drawArc(
                                        color = Color(0xFF4ADE80),
                                        startAngle = -90f,
                                        sweepAngle = 360f * sceneryAnalysis.armProgress,
                                        useCenter = false,
                                        style = Stroke(width = 4.dp.toPx(), cap = StrokeCap.Round)
                                    )
                                }
                            }
                            Box(
                                modifier = Modifier
                                    .size(76.dp)
                                    .border(3.5.dp, shutterRingColor, CircleShape)
                                    .padding(6.dp)
                                    .clip(CircleShape)
                                    .background(if (camState.isCapturing) shutterRingColor else Color.White)
                                    .clickable(enabled = !camState.isCapturing) {
                                        haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                                        shutterFlash = true
                                        controller.capturePhoto(
                                            grade = activeGrade,
                                            cubeLut = activeCubeLut,
                                            frameStyle = FrameExportStyle.OFF
                                        )
                                    },
                                contentAlignment = Alignment.Center
                            ) {
                                if (camState.isCapturing) {
                                    CircularProgressIndicator(
                                        modifier = Modifier.size(30.dp),
                                        color = Color.Black,
                                        strokeWidth = 2.5.dp
                                    )
                                }
                            }
                        }

                        // Camera Flip (>=48dp)
                        Box(
                            modifier = Modifier
                                .size(50.dp)
                                .clip(CircleShape)
                                .background(Color(0xAA18181E))
                                .border(1.5.dp, Color(0x66FFFFFF), CircleShape)
                                .clickable(enabled = frontLenses.isNotEmpty() && backLenses.isNotEmpty()) {
                                    haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    val target = if (isFront) lastBackLensId else defaultFrontId
                                    requestCameraChange(target, 1f)
                                },
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = "FLIP",
                                color = Color.White,
                                fontFamily = FontFamily.Monospace,
                                fontWeight = FontWeight.Bold,
                                fontSize = 10.sp
                            )
                        }

                        // Dedicated PRO Button (>=48dp)
                        Box(
                            modifier = Modifier
                                .size(50.dp)
                                .clip(CircleShape)
                                .background(if (showProSheet) Color(0xFFFFB300) else Color(0xAA18181E))
                                .border(
                                    1.5.dp,
                                    if (showProSheet) Color(0xFFFFB300) else Color(0x66FFFFFF),
                                    CircleShape
                                )
                                .clickable {
                                    haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    showProSheet = !showProSheet
                                },
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = "PRO",
                                color = if (showProSheet) Color.Black else Color(0xFFFFB300),
                                fontFamily = FontFamily.Monospace,
                                fontWeight = FontWeight.Bold,
                                fontSize = 10.sp
                            )
                        }
                    }
                }
            }
        }

        if (showFrameSheet) {
            PostCaptureFrameSheet(
                initialPhoto = frameSheetInitialPhoto,
                initialStyle = FrameExportStyle.OFF,
                onExported = { exported ->
                    toastMessage = "Exported ${exported.fileName} (${exported.sizeKb} KB)"
                },
                onClose = { showFrameSheet = false }
            )
        }

        if (showProfiler) {
            ProfilerOverlay(profile = profile, onClose = { showProfiler = false })
        }
    }
}

@Composable
private fun FramingCoachOverlay(
    showGrid: Boolean,
    aspectGuide: AspectGuide,
    coachMode: CoachMode,
    telemetry: FramingTelemetry,
    modifier: Modifier = Modifier
) {
    Canvas(modifier = modifier) {
        val w = size.width
        val h = size.height
        val cx = w * 0.5f
        val cy = h * 0.48f

        // 1. Subtle 3x3 Rule of Thirds Grid
        if (showGrid) {
            val gridColor = Color(0x38FFFFFF)
            val x1 = w / 3f; val x2 = w * 2f / 3f
            val y1 = h / 3f; val y2 = h * 2f / 3f
            drawLine(gridColor, Offset(x1, 0f), Offset(x1, h), strokeWidth = 1.2f)
            drawLine(gridColor, Offset(x2, 0f), Offset(x2, h), strokeWidth = 1.2f)
            drawLine(gridColor, Offset(0f, y1), Offset(w, y1), strokeWidth = 1.2f)
            drawLine(gridColor, Offset(0f, y2), Offset(w, y2), strokeWidth = 1.2f)
        }

        // 2. Centered Aspect Guide (2.39:1, 4:5, 1:1)
        val targetRatio = aspectGuide.ratio
        if (targetRatio != null && w > 1f && h > 1f) {
            val effectiveRatio = if (aspectGuide == AspectGuide.CINEMA_2_39 || w > h) {
                targetRatio
            } else {
                targetRatio
            }
            val viewRatio = w / h
            val boxW: Float
            val boxH: Float
            if (effectiveRatio > viewRatio) {
                boxW = w * 0.96f
                boxH = boxW / effectiveRatio
            } else {
                boxH = h * 0.86f
                boxW = min(w * 0.96f, boxH * effectiveRatio)
            }
            val left = (w - boxW) * 0.5f
            val top = (h - boxH) * 0.5f
            val guideColor = Color(0xAAFFB300)
            drawRect(
                color = guideColor,
                topLeft = Offset(left, top),
                size = Size(boxW, boxH),
                style = Stroke(width = 1.8f)
            )
        }

        // 3. Visual-Only Horizon Level / Flat-Lay Bullseye
        if (coachMode != CoachMode.OFF) {
            val levelColor = if (telemetry.isLevel) Color(0xFF4ADE80) else Color(0xCCFFFFFF)
            val accentColor = if (telemetry.isLevel && telemetry.isSteady) Color(0xFF4ADE80) else Color(0xFFFFB300)

            if (telemetry.isFlatLay) {
                val targetR = 26f
                drawCircle(
                    color = levelColor,
                    radius = targetR,
                    center = Offset(cx, cy),
                    style = Stroke(width = 2.2f)
                )
                val bx = cx + telemetry.flatOffsetX * 85f
                val by = cy - telemetry.flatOffsetY * 85f
                drawCircle(color = accentColor, radius = 10f, center = Offset(bx, by))
            } else {
                drawLine(Color(0x88FFFFFF), Offset(cx - 72f, cy), Offset(cx - 48f, cy), strokeWidth = 2.2f, cap = StrokeCap.Round)
                drawLine(Color(0x88FFFFFF), Offset(cx + 48f, cy), Offset(cx + 72f, cy), strokeWidth = 2.2f, cap = StrokeCap.Round)

                rotate(degrees = telemetry.rollErrorDeg, pivot = Offset(cx, cy)) {
                    drawLine(
                        color = levelColor,
                        start = Offset(cx - 42f, cy),
                        end = Offset(cx + 42f, cy),
                        strokeWidth = if (telemetry.isLevel) 3.4f else 2.2f,
                        cap = StrokeCap.Round
                    )
                }
            }
        }
    }
}

@Composable
private fun MiniControlChip(text: String, active: Boolean, onClick: () -> Unit) {
    Surface(
        color = if (active) Color(0xFFFFB300) else Color(0x28FFFFFF),
        shape = RoundedCornerShape(10.dp),
        modifier = Modifier
            .sizeIn(minWidth = 48.dp, minHeight = 48.dp)
            .clickable(onClick = onClick)
    ) {
        Box(
            modifier = Modifier.padding(horizontal = 10.dp),
            contentAlignment = Alignment.Center
        ) {
            Text(
                text = text,
                color = if (active) Color.Black else Color.White,
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.Bold,
                fontSize = 10.sp
            )
        }
    }
}

@Composable
private fun GradeSliderRow(
    label: String,
    value: Float,
    range: ClosedFloatingPointRange<Float>,
    display: String,
    onChange: (Float) -> Unit
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 36.dp)
    ) {
        Text(
            text = label,
            color = Color(0xFFC8C8D2),
            fontFamily = FontFamily.Monospace,
            fontSize = 10.sp,
            modifier = Modifier.width(62.dp)
        )
        Slider(
            value = value.coerceIn(range.start, range.endInclusive),
            onValueChange = onChange,
            valueRange = range,
            colors = SliderDefaults.colors(
                thumbColor = Color(0xFFFFB300),
                activeTrackColor = Color(0xFFFFB300),
                inactiveTrackColor = Color(0x44FFFFFF)
            ),
            modifier = Modifier.weight(1f)
        )
        Text(
            text = display,
            color = Color(0xFFFFB300),
            fontFamily = FontFamily.Monospace,
            fontSize = 10.sp,
            modifier = Modifier.width(40.dp)
        )
    }
}

@Composable
private fun SlidingLensBar(
    slots: List<LensBarSlot>,
    selectedIndex: Int,
    onSelect: (LensBarSlot) -> Unit
) {
    val slotWidth = 54.dp
    val slotHeight = 48.dp
    val slotGap = 4.dp
    val stepWidth = slotWidth + slotGap

    val indicatorOffset by animateDpAsState(
        targetValue = stepWidth * selectedIndex.coerceIn(0, (slots.size - 1).coerceAtLeast(0)),
        animationSpec = spring(dampingRatio = 0.80f, stiffness = 420f),
        label = "slidingYellowPill"
    )

    Surface(
        color = Color(0xAA121216),
        shape = CircleShape
    ) {
        Box(modifier = Modifier.padding(horizontal = 4.dp, vertical = 3.dp)) {
            Box(
                modifier = Modifier
                    .offset(x = indicatorOffset)
                    .width(slotWidth)
                    .height(slotHeight)
                    .clip(CircleShape)
                    .background(Color(0xFFFFB300))
            )

            Row(
                horizontalArrangement = Arrangement.spacedBy(slotGap),
                verticalAlignment = Alignment.CenterVertically
            ) {
                slots.forEachIndexed { idx, slot ->
                    val isSelected = idx == selectedIndex
                    val textColor by animateColorAsState(
                        targetValue = if (isSelected) Color.Black else Color.White,
                        animationSpec = tween(durationMillis = 160),
                        label = "slotTextColor"
                    )
                    Box(
                        modifier = Modifier
                            .width(slotWidth)
                            .height(slotHeight)
                            .clip(CircleShape)
                            .clickable(
                                interactionSource = remember { MutableInteractionSource() },
                                indication = null
                            ) { onSelect(slot) },
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = slot.label,
                            color = textColor,
                            fontFamily = FontFamily.Monospace,
                            fontWeight = FontWeight.Bold,
                            fontSize = 12.sp,
                            maxLines = 1
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun RgbHistogramOverlay(histogram: RgbHistogram, modifier: Modifier = Modifier) {
    Surface(
        color = Color(0xB80E0E12),
        shape = RoundedCornerShape(10.dp),
        modifier = modifier
            .width(136.dp)
            .height(54.dp)
            .border(1.dp, Color(0x33FFFFFF), RoundedCornerShape(10.dp))
    ) {
        Canvas(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 6.dp, vertical = 5.dp)
        ) {
            val w = size.width
            val h = size.height
            fun drawChannel(bins: FloatArray, strokeColor: Color) {
                if (bins.isEmpty()) return
                val path = Path()
                val stepX = w / (bins.size - 1).coerceAtLeast(1)
                for (i in bins.indices) {
                    val x = i * stepX
                    val y = h - (bins[i].coerceIn(0f, 1f) * h)
                    if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
                }
                drawPath(path = path, color = strokeColor, style = Stroke(width = 2.0f))
            }
            drawChannel(histogram.bBins, Color(0xCC4DA6FF))
            drawChannel(histogram.gBins, Color(0xCC4ADE80))
            drawChannel(histogram.rBins, Color(0xCCFF5A5A))
        }
    }
}

@Composable
private fun ProfilerOverlay(profile: DeviceProfile, onClose: () -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0xEE0A0A0C))
            .systemBarsPadding()
            .padding(16.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = "HARDWARE PROFILER",
                color = Color(0xFFFFB300),
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.Bold,
                fontSize = 15.sp
            )
            TextButton(
                onClick = onClose,
                modifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp)
            ) {
                Text("CLOSE", color = Color.White, fontFamily = FontFamily.Monospace)
            }
        }
        Spacer(modifier = Modifier.height(8.dp))
        Text(
            text = "${profile.deviceName} • Android ${profile.androidVersion} (API ${profile.apiLevel})",
            color = Color.White,
            fontFamily = FontFamily.Monospace,
            fontSize = 12.sp
        )
        Text(
            text = String.format(
                Locale.US,
                "RAM: %.2f GB • GLES %s • %s",
                profile.totalRamGb,
                profile.glesVersion,
                profile.tier.label
            ),
            color = Color(0xFFB0B0B8),
            fontFamily = FontFamily.Monospace,
            fontSize = 11.sp
        )
        Spacer(modifier = Modifier.height(12.dp))
        LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            items(profile.lenses) { lens ->
                Surface(
                    color = Color(0xFF16161A),
                    shape = RoundedCornerShape(10.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(modifier = Modifier.padding(12.dp)) {
                        Text(
                            text = "ID ${lens.cameraId} • ${lens.facing} (${lens.zoomLabel}) • ${lens.hardwareLevel}",
                            color = Color.White,
                            fontFamily = FontFamily.Monospace,
                            fontWeight = FontWeight.SemiBold,
                            fontSize = 13.sp
                        )
                        Text(
                            text = "Std: ${DeviceCapabilityProfiler.formatMp(lens.maxStandardMp)} (${lens.maxStandardRes}) | f/${lens.aperture ?: "?"} | ${lens.equiv35mm ?: "?"}mm eq",
                            color = Color(0xFFB0B0B8),
                            fontFamily = FontFamily.Monospace,
                            fontSize = 11.sp
                        )
                        val extText = lens.supportedExtensions.ifEmpty { listOf("NONE") }.joinToString(", ")
                        Text(
                            text = "OEM Extensions: $extText | RAW: ${lens.supportsRaw} | Manual: ${lens.supportsManualSensor}",
                            color = Color(0xFF8E8E98),
                            fontFamily = FontFamily.Monospace,
                            fontSize = 11.sp
                        )
                    }
                }
            }
        }
    }
}

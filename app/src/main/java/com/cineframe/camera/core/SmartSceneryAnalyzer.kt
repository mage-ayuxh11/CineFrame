package com.cineframe.camera.core

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Rect
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.SystemClock
import android.util.Log
import com.cineframe.camera.render.ReadbackFrame
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.face.Face
import com.google.mlkit.vision.face.FaceDetection
import com.google.mlkit.vision.face.FaceDetectorOptions
import com.google.mlkit.vision.face.FaceLandmark
import com.google.mlkit.vision.label.ImageLabel
import com.google.mlkit.vision.label.ImageLabeling
import com.google.mlkit.vision.label.defaults.ImageLabelerOptions
import com.google.mlkit.vision.objects.DetectedObject
import com.google.mlkit.vision.objects.ObjectDetection
import com.google.mlkit.vision.objects.defaults.ObjectDetectorOptions
import java.nio.ByteBuffer
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

enum class AutoShutterState {
    OFF,
    SEARCHING,
    ARMING,
    FIRED,
    COOLDOWN
}

data class SceneryScoreBreakdown(
    val composition: Int = 0, // 0..40
    val sharpness: Int = 0,   // 0..25
    val exposure: Int = 0,    // 0..20
    val level: Int = 0        // 0..15
) {
    val total: Int get() = (composition + sharpness + exposure + level).coerceIn(0, 100)
}

data class SceneryAnalysis(
    val state: AutoShutterState = AutoShutterState.OFF,
    val sceneLabel: String = "",
    val breakdown: SceneryScoreBreakdown = SceneryScoreBreakdown(),
    val totalScore: Int = 0,
    val hasCutFace: Boolean = false,
    val hint: String = "",
    val armProgress: Float = 0f,
    val isSteady: Boolean = false,
    val usesGyroscope: Boolean = false,
    val subjectCount: Int = 0,
    val faceCount: Int = 0,
    val waitingSceneChange: Boolean = false,
    val laplacianVariance: Float = 0f
)

private data class PixelMetrics(
    val lumaGrid: FloatArray,
    val laplacianVar: Float,
    val horizonYNorm: Float?,
    val horizonStrength: Float,
    val clippedFrac: Float,
    val crushedFrac: Float,
    val meanLuma: Float
)

private data class CompositionEval(
    val score: Int,
    val hasCutFace: Boolean,
    val hint: String,
    val primaryCenterX: Float?,
    val primaryCenterY: Float?
)

/**
 * Offline scene, subject, face, exposure, sharpness, and gyroscope stability analyzer (SPEC §5.4).
 * Consumes ~480x360 upright ungraded PBO readback frames every ~350 ms.
 */
class SmartSceneryAnalyzer(
    context: Context,
    private val onAnalysisUpdated: (SceneryAnalysis) -> Unit,
    private val onAutoShutterFire: () -> Unit
) : SensorEventListener {

    companion object {
        private const val TAG = "CineSmart"
        private const val ARM_SCORE_THRESHOLD = 70
        private const val CANCEL_SCORE_THRESHOLD = 62
        private const val CUT_FACE_SCORE_CAP = 56
        private const val HOLD_DURATION_MS = 1500L
        private const val POST_SHOT_COOLDOWN_MS = 3000L

        private const val GRID_W = 12
        private const val GRID_H = 9
        private const val GYRO_JOLT_RAD_S = 0.14f
        private const val GYRO_STEADY_SMOOTH_RAD_S = 0.08f
        private const val ACCEL_JOLT_THRESHOLD = 0.55f
        private const val ACCEL_STEADY_SMOOTH = 0.35f
    }

    private val sensorManager = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    private val gyroSensor: Sensor? = sensorManager.getDefaultSensor(Sensor.TYPE_GYROSCOPE)
    private val accelSensor: Sensor? = sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)

    private val labeler = ImageLabeling.getClient(
        ImageLabelerOptions.Builder()
            .setConfidenceThreshold(0.55f)
            .build()
    )
    private val objectDetector = ObjectDetection.getClient(
        ObjectDetectorOptions.Builder()
            .setDetectorMode(ObjectDetectorOptions.STREAM_MODE)
            .enableClassification()
            .build()
    )
    private val faceDetector = FaceDetection.getClient(
        FaceDetectorOptions.Builder()
            .setPerformanceMode(FaceDetectorOptions.PERFORMANCE_MODE_FAST)
            .setLandmarkMode(FaceDetectorOptions.LANDMARK_MODE_ALL)
            .build()
    )

    private val workerExecutor = Executors.newSingleThreadExecutor()
    private val frameBusy = AtomicBoolean(false)
    private val stateLock = Any()

    private var reusableBitmap: Bitmap? = null
    private var reusableLuma: FloatArray = FloatArray(0)

    // Configuration / guard flags
    @Volatile private var analyzerEnabled = false
    @Volatile private var autoShutterEnabled = false
    @Volatile private var captureBlocked = false

    // Sensor stability & level tracking
    private var sensorsRegistered = false
    private var smoothGyro = 0f
    private var instantGyro = 0f
    private var smoothAccelShake = 0f
    private var prevAx = 0f
    private var prevAy = 9.81f
    private var prevAz = 0f
    private var accelInitialized = false
    private var gravX = 0f
    private var gravY = 9.81f
    private var gravZ = 0f
    private var rollErrorDeg = 0f
    private var isFlatLay = false
    private var isSteady = false
    private var lastSensorEmitMs = 0L

    // Scene sharpness & change tracking
    private var recentBestLapVar = 0f
    private var prevGrid: FloatArray? = null
    private var latestSubjectX: Float? = null
    private var latestSubjectY: Float? = null
    private var shotGrid: FloatArray? = null
    private var shotLabel: String = ""
    private var shotSubjectX: Float? = null
    private var shotSubjectY: Float? = null
    private var sceneChangedSinceShot = true

    // State machine
    private var state = AutoShutterState.OFF
    private var holdStartMs = 0L
    private var firedAtMs = 0L
    private var latestAnalysis = SceneryAnalysis(usesGyroscope = gyroSensor != null)

    fun start() {
        synchronized(stateLock) {
            analyzerEnabled = true
            if (state == AutoShutterState.OFF) {
                state = AutoShutterState.SEARCHING
            }
            if (!sensorsRegistered) {
                gyroSensor?.let {
                    sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_UI)
                }
                accelSensor?.let {
                    sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_UI)
                }
                sensorsRegistered = true
            }
            resetHoldLocked()
        }
        emitCurrentAnalysis()
    }

    fun stop() {
        synchronized(stateLock) {
            analyzerEnabled = false
            state = AutoShutterState.OFF
            holdStartMs = 0L
            if (sensorsRegistered) {
                sensorManager.unregisterListener(this)
                sensorsRegistered = false
            }
            accelInitialized = false
            smoothGyro = 0f
            smoothAccelShake = 0f
            isSteady = false
            latestAnalysis = SceneryAnalysis(
                state = AutoShutterState.OFF,
                usesGyroscope = gyroSensor != null
            )
        }
        emitCurrentAnalysis()
    }

    fun release() {
        stop()
        workerExecutor.execute {
            runCatching { labeler.close() }
            runCatching { objectDetector.close() }
            runCatching { faceDetector.close() }
            reusableBitmap?.recycle()
            reusableBitmap = null
        }
        workerExecutor.shutdown()
    }

    fun setAutoShutterEnabled(enabled: Boolean) {
        synchronized(stateLock) {
            if (autoShutterEnabled == enabled) return
            autoShutterEnabled = enabled
            if (!enabled) {
                holdStartMs = 0L
                if (state == AutoShutterState.ARMING || state == AutoShutterState.FIRED || state == AutoShutterState.COOLDOWN) {
                    state = if (analyzerEnabled) AutoShutterState.SEARCHING else AutoShutterState.OFF
                }
            } else if (analyzerEnabled && state == AutoShutterState.OFF) {
                state = AutoShutterState.SEARCHING
            }
            refreshArmingStateLocked(SystemClock.uptimeMillis())
        }
        emitCurrentAnalysis()
    }

    fun setCaptureBlocked(blocked: Boolean) {
        synchronized(stateLock) {
            if (captureBlocked == blocked) return
            captureBlocked = blocked
            if (blocked) {
                resetHoldLocked()
                if (state == AutoShutterState.ARMING) {
                    state = AutoShutterState.SEARCHING
                }
            }
            refreshArmingStateLocked(SystemClock.uptimeMillis())
        }
        emitCurrentAnalysis()
    }

    fun resetSceneHistory() {
        synchronized(stateLock) {
            recentBestLapVar = 0f
            prevGrid = null
        }
    }

    fun analyzeFrame(frame: ReadbackFrame, onDone: () -> Unit) {
        if (!analyzerEnabled || frame.width < 16 || frame.height < 16) {
            onDone()
            return
        }
        if (!frameBusy.compareAndSet(false, true)) {
            onDone()
            return
        }

        workerExecutor.execute {
            try {
                val bmp = prepareBitmap(frame)
                val metrics = computePixelMetrics(frame.rgbaBytes, frame.width, frame.height)
                val input = InputImage.fromBitmap(bmp, 0)

                val labelTask = labeler.process(input)
                val objTask = objectDetector.process(input)
                val faceTask = faceDetector.process(input)

                Tasks.await(Tasks.whenAllComplete(labelTask, objTask, faceTask))

                val labels = if (labelTask.isSuccessful) labelTask.result.orEmpty() else emptyList()
                val objects = if (objTask.isSuccessful) objTask.result.orEmpty() else emptyList()
                val faces = if (faceTask.isSuccessful) faceTask.result.orEmpty() else emptyList()

                updateFromVisionResults(frame, metrics, labels, objects, faces)
            } catch (t: Throwable) {
                Log.w(TAG, "Scenery analysis error: ${t.message}")
            } finally {
                frameBusy.set(false)
                onDone()
            }
        }
    }

    override fun onSensorChanged(event: SensorEvent) {
        val nowMs = SystemClock.uptimeMillis()
        var fireNow = false
        var shouldEmit = false

        synchronized(stateLock) {
            if (!analyzerEnabled) return

            when (event.sensor.type) {
                Sensor.TYPE_GYROSCOPE -> {
                    val wx = event.values[0]
                    val wy = event.values[1]
                    val wz = event.values[2]
                    val mag = sqrt(wx * wx + wy * wy + wz * wz)
                    instantGyro = mag
                    smoothGyro += 0.25f * (mag - smoothGyro)
                    isSteady = smoothGyro < GYRO_STEADY_SMOOTH_RAD_S && mag < GYRO_JOLT_RAD_S
                    if (!isSteady) {
                        resetHoldLocked()
                    }
                }
                Sensor.TYPE_ACCELEROMETER -> {
                    val ax = event.values[0]
                    val ay = event.values[1]
                    val az = event.values[2]
                    if (!accelInitialized) {
                        gravX = ax; gravY = ay; gravZ = az
                        prevAx = ax; prevAy = ay; prevAz = az
                        accelInitialized = true
                    } else {
                        gravX += 0.20f * (ax - gravX)
                        gravY += 0.20f * (ay - gravY)
                        gravZ += 0.20f * (az - gravZ)
                        val shake = abs(ax - prevAx) + abs(ay - prevAy) + abs(az - prevAz)
                        smoothAccelShake += 0.25f * (shake - smoothAccelShake)
                        prevAx = ax; prevAy = ay; prevAz = az
                        if (gyroSensor == null) {
                            isSteady = smoothAccelShake < ACCEL_STEADY_SMOOTH && shake < ACCEL_JOLT_THRESHOLD
                            if (!isSteady) {
                                resetHoldLocked()
                            }
                        }
                    }

                    isFlatLay = abs(gravZ) > 8.2f
                    if (isFlatLay) {
                        rollErrorDeg = 0f
                    } else {
                        val rawDeg = Math.toDegrees(atan2(gravX.toDouble(), gravY.toDouble())).toFloat()
                        val nearest90 = (rawDeg / 90f).roundToInt() * 90f
                        rollErrorDeg = (rawDeg - nearest90).coerceIn(-45f, 45f)
                    }
                }
            }

            fireNow = refreshArmingStateLocked(nowMs)
            if (fireNow || (nowMs - lastSensorEmitMs) >= 40L) {
                lastSensorEmitMs = nowMs
                shouldEmit = true
            }
        }

        if (shouldEmit) emitCurrentAnalysis()
        if (fireNow) onAutoShutterFire()
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}

    private fun prepareBitmap(frame: ReadbackFrame): Bitmap {
        var bmp = reusableBitmap
        if (bmp == null || bmp.isRecycled || bmp.width != frame.width || bmp.height != frame.height) {
            bmp?.recycle()
            bmp = Bitmap.createBitmap(frame.width, frame.height, Bitmap.Config.ARGB_8888)
            reusableBitmap = bmp
        }
        bmp.copyPixelsFromBuffer(ByteBuffer.wrap(frame.rgbaBytes))
        return bmp
    }

    private fun computePixelMetrics(rgba: ByteArray, w: Int, h: Int): PixelMetrics {
        val needed = w * h
        if (reusableLuma.size != needed) {
            reusableLuma = FloatArray(needed)
        }
        val luma = reusableLuma

        var clipped = 0
        var crushed = 0
        var sumLuma = 0.0
        var off = 0
        for (i in 0 until needed) {
            val r = rgba[off].toInt() and 0xFF
            val g = rgba[off + 1].toInt() and 0xFF
            val b = rgba[off + 2].toInt() and 0xFF
            off += 4
            val y = 0.299f * r + 0.587f * g + 0.114f * b
            luma[i] = y
            sumLuma += y
            if (y >= 248f) clipped++
            if (y <= 10f) crushed++
        }

        // 12x9 coarse spatial grid for scene-change gating
        val grid = FloatArray(GRID_W * GRID_H)
        val gridCounts = IntArray(GRID_W * GRID_H)
        for (y in 0 until h step 2) {
            val gy = ((y * GRID_H) / h).coerceIn(0, GRID_H - 1)
            val row = y * w
            for (x in 0 until w step 2) {
                val gx = ((x * GRID_W) / w).coerceIn(0, GRID_W - 1)
                val gi = gy * GRID_W + gx
                grid[gi] += luma[row + x]
                gridCounts[gi]++
            }
        }
        for (i in grid.indices) {
            if (gridCounts[i] > 0) grid[i] /= gridCounts[i].toFloat()
        }

        // Laplacian variance inside center 75% region (step=2 for speed)
        val x0 = (w / 8).coerceAtLeast(1)
        val x1 = ((7 * w) / 8).coerceAtMost(w - 2)
        val y0 = (h / 8).coerceAtLeast(1)
        val y1 = ((7 * h) / 8).coerceAtMost(h - 2)
        var lapSum = 0.0
        var lapSumSq = 0.0
        var lapCnt = 0
        for (y in y0..y1 step 2) {
            val row = y * w
            val rowUp = (y - 1) * w
            val rowDn = (y + 1) * w
            for (x in x0..x1 step 2) {
                val c = luma[row + x]
                val lap = 4f * c - luma[rowUp + x] - luma[rowDn + x] - luma[row + x - 1] - luma[row + x + 1]
                lapSum += lap
                lapSumSq += lap * lap
                lapCnt++
            }
        }
        val lapVar = if (lapCnt > 0) {
            val mean = lapSum / lapCnt
            ((lapSumSq / lapCnt) - mean * mean).toFloat().coerceAtLeast(0f)
        } else {
            0f
        }

        // Strongest horizontal horizon line (15%..85% height) for no-subject landscapes
        val hyStart = (h * 0.15f).toInt().coerceAtLeast(3)
        val hyEnd = (h * 0.85f).toInt().coerceAtMost(h - 4)
        var bestHorizonY: Float? = null
        var bestHorizonStrength = 0f
        val hxSpan = ((w * 0.7f) / 4f).coerceAtLeast(1f)
        for (y in hyStart..hyEnd step 2) {
            val up = (y - 3) * w
            val dn = (y + 3) * w
            var rowDiff = 0f
            for (x in (w * 0.15f).toInt() until (w * 0.85f).toInt() step 4) {
                rowDiff += abs(luma[dn + x] - luma[up + x])
            }
            val avgDiff = rowDiff / hxSpan
            if (avgDiff > bestHorizonStrength) {
                bestHorizonStrength = avgDiff
                bestHorizonY = y.toFloat() / h.toFloat()
            }
        }

        return PixelMetrics(
            lumaGrid = grid,
            laplacianVar = lapVar,
            horizonYNorm = bestHorizonY,
            horizonStrength = bestHorizonStrength,
            clippedFrac = clipped.toFloat() / needed.toFloat(),
            crushedFrac = crushed.toFloat() / needed.toFloat(),
            meanLuma = (sumLuma / needed.toDouble()).toFloat()
        )
    }

    private fun gridMad(a: FloatArray?, b: FloatArray?): Float {
        if (a == null || b == null || a.size != b.size) return Float.MAX_VALUE
        var sum = 0f
        for (i in a.indices) {
            sum += abs(a[i] - b[i])
        }
        return sum / a.size.toFloat()
    }

    private fun updateFromVisionResults(
        frame: ReadbackFrame,
        metrics: PixelMetrics,
        labels: List<ImageLabel>,
        objects: List<DetectedObject>,
        faces: List<Face>
    ) {
        val nowMs = SystemClock.uptimeMillis()
        val topLabel = labels.maxByOrNull { it.confidence }?.text ?: ""

        val compEval = evaluateComposition(
            w = frame.width,
            h = frame.height,
            isFront = frame.isFrontCamera,
            faces = faces,
            objects = objects,
            horizonYNorm = metrics.horizonYNorm,
            horizonStrength = metrics.horizonStrength
        )

        var fireNow = false
        synchronized(stateLock) {
            if (!analyzerEnabled) return

            // Reset adaptive sharpness baseline when scene changes appreciably (so plain sky is never punished)
            val sceneShiftMad = gridMad(prevGrid, metrics.lumaGrid)
            if (prevGrid == null || sceneShiftMad > 12f) {
                recentBestLapVar = metrics.laplacianVar
            } else {
                recentBestLapVar = maxOf(recentBestLapVar * 0.985f, metrics.laplacianVar)
            }
            prevGrid = metrics.lumaGrid
            latestSubjectX = compEval.primaryCenterX
            latestSubjectY = compEval.primaryCenterY

            // Track whether scene changed enough since last auto-shot (SPEC §5.4 cooldown requirement)
            if (!sceneChangedSinceShot && shotGrid != null) {
                val madFromShot = gridMad(shotGrid, metrics.lumaGrid)
                val subjectShifted = if (compEval.primaryCenterX != null && shotSubjectX != null &&
                    compEval.primaryCenterY != null && shotSubjectY != null
                ) {
                    hypot(
                        (compEval.primaryCenterX - shotSubjectX!!).toDouble(),
                        (compEval.primaryCenterY - shotSubjectY!!).toDouble()
                    ) > 0.12
                } else {
                    false
                }
                val labelChanged = topLabel.isNotEmpty() && shotLabel.isNotEmpty() && topLabel != shotLabel
                if (madFromShot > 8.0f || subjectShifted || labelChanged) {
                    sceneChangedSinceShot = true
                }
            }

            // Sharpness (25): compare with adaptive scene best; near-flat scenes avoid unfair penalty
            val sharpnessScore = if (recentBestLapVar < 1.5f) {
                23
            } else {
                val ratio = (metrics.laplacianVar / recentBestLapVar).coerceIn(0f, 1f)
                (25f * sqrt(ratio)).roundToInt().coerceIn(0, 25)
            }

            // Exposure (20): penalize clipped highlights & crushed shadows
            var expScore = 20f
            if (metrics.clippedFrac > 0.03f) {
                expScore -= ((metrics.clippedFrac - 0.03f) / 0.20f).coerceIn(0f, 1f) * 10f
            }
            if (metrics.crushedFrac > 0.16f) {
                expScore -= ((metrics.crushedFrac - 0.16f) / 0.45f).coerceIn(0f, 1f) * 10f
            }
            if (metrics.meanLuma < 20f) {
                expScore -= ((20f - metrics.meanLuma) / 20f).coerceIn(0f, 1f) * 4f
            } else if (metrics.meanLuma > 225f) {
                expScore -= ((metrics.meanLuma - 225f) / 30f).coerceIn(0f, 1f) * 4f
            }
            val exposureScore = expScore.roundToInt().coerceIn(0, 20)

            // Level (15): tilt within 2 degrees -> 15; full points for top-down flat-lay shots
            val levelScore = when {
                isFlatLay || abs(rollErrorDeg) <= 2.0f -> 15
                abs(rollErrorDeg) >= 10.0f -> 0
                else -> (((10.0f - abs(rollErrorDeg)) / 8.0f) * 15f).roundToInt().coerceIn(0, 15)
            }

            val rawBreakdown = SceneryScoreBreakdown(
                composition = compEval.score,
                sharpness = sharpnessScore,
                exposure = exposureScore,
                level = levelScore
            )
            // Cut face strictly locks total score below arm/cancel thresholds
            val cappedTotal = if (compEval.hasCutFace) {
                min(rawBreakdown.total, CUT_FACE_SCORE_CAP)
            } else {
                rawBreakdown.total
            }

            val lowHint = pickShortHint(
                compEval = compEval,
                breakdown = rawBreakdown,
                totalScore = cappedTotal,
                metrics = metrics
            )

            latestAnalysis = latestAnalysis.copy(
                sceneLabel = topLabel,
                breakdown = rawBreakdown,
                totalScore = cappedTotal,
                hasCutFace = compEval.hasCutFace,
                hint = lowHint,
                subjectCount = objects.size,
                faceCount = faces.size,
                waitingSceneChange = !sceneChangedSinceShot,
                laplacianVariance = metrics.laplacianVar
            )

            fireNow = refreshArmingStateLocked(nowMs)
        }

        emitCurrentAnalysis()
        if (fireNow) onAutoShutterFire()
    }

    private fun evaluateComposition(
        w: Int,
        h: Int,
        isFront: Boolean,
        faces: List<Face>,
        objects: List<DetectedObject>,
        horizonYNorm: Float?,
        horizonStrength: Float
    ): CompositionEval {
        val marginX = w * 0.02f
        val marginY = h * 0.02f

        if (faces.isNotEmpty()) {
            val anyFaceCut = faces.any { f -> isBoxCut(f.boundingBox, w, h, marginX, marginY) }
            val mainFace = faces.maxByOrNull { it.boundingBox.width() * it.boundingBox.height() }!!
            val box = mainFace.boundingBox

            // Eyes point for faces when landmarks available, otherwise upper third of face box
            val leftEye = mainFace.getLandmark(FaceLandmark.LEFT_EYE)?.position
            val rightEye = mainFace.getLandmark(FaceLandmark.RIGHT_EYE)?.position
            val targetPtX = when {
                leftEye != null && rightEye != null -> ((leftEye.x + rightEye.x) * 0.5f) / w
                else -> box.centerX().toFloat() / w
            }.coerceIn(0f, 1f)
            val targetPtY = when {
                leftEye != null && rightEye != null -> ((leftEye.y + rightEye.y) * 0.5f) / h
                else -> (box.top + box.height() * 0.36f) / h
            }.coerceIn(0f, 1f)

            val (anchorX, anchorY, dist) = nearestCompositionAnchor(targetPtX, targetPtY, allowCenter = true)
            var score = (40f - dist * 110f).roundToInt().coerceIn(8, 40)
            if (anyFaceCut) {
                score = min(score, 18)
            }

            val hint = when {
                isBoxCut(box, w, h, marginX, marginY) -> directionToCenterBoxHint(box, w, h, isFront)
                anyFaceCut -> "Include full face"
                score < 32 -> directionHint(targetPtX, targetPtY, anchorX, anchorY, isFront)
                else -> ""
            }
            return CompositionEval(
                score = score,
                hasCutFace = anyFaceCut,
                hint = hint,
                primaryCenterX = targetPtX,
                primaryCenterY = targetPtY
            )
        }

        if (objects.isNotEmpty()) {
            val mainObj = objects.maxByOrNull { o ->
                val area = o.boundingBox.width() * o.boundingBox.height()
                if (o.labels.isNotEmpty()) area * 2 else area
            }!!
            val box = mainObj.boundingBox
            val cx = (box.centerX().toFloat() / w).coerceIn(0f, 1f)
            val cy = (box.centerY().toFloat() / h).coerceIn(0f, 1f)
            val cutEdge = isBoxCut(box, w, h, w * 0.015f, h * 0.015f)

            val (anchorX, anchorY, dist) = nearestCompositionAnchor(cx, cy, allowCenter = true)
            var score = (40f - dist * 105f).roundToInt().coerceIn(10, 40)
            if (cutEdge) score = (score - 8).coerceAtLeast(10)

            val hint = when {
                cutEdge -> directionToCenterBoxHint(box, w, h, isFront)
                score < 32 -> directionHint(cx, cy, anchorX, anchorY, isFront)
                else -> ""
            }
            return CompositionEval(
                score = score,
                hasCutFace = false,
                hint = hint,
                primaryCenterX = cx,
                primaryCenterY = cy
            )
        }

        // No subject detected: check if horizon sits cleanly near a third line (1/3 or 2/3)
        if (horizonYNorm != null && horizonStrength >= 9f) {
            val dTopThird = abs(horizonYNorm - (1f / 3f))
            val dBotThird = abs(horizonYNorm - (2f / 3f))
            val targetThird = if (dTopThird <= dBotThird) 1f / 3f else 2f / 3f
            val bestDist = min(dTopThird, dBotThird)
            val score = (40f - bestDist * 95f).roundToInt().coerceIn(14, 40)
            val hint = if (score < 31) {
                if (horizonYNorm < targetThird) "Tilt slightly up" else "Tilt slightly down"
            } else {
                ""
            }
            return CompositionEval(
                score = score,
                hasCutFace = false,
                hint = hint,
                primaryCenterX = null,
                primaryCenterY = horizonYNorm
            )
        }

        return CompositionEval(
            score = 28,
            hasCutFace = false,
            hint = "",
            primaryCenterX = null,
            primaryCenterY = null
        )
    }

    private fun isBoxCut(box: Rect, w: Int, h: Int, mx: Float, my: Float): Boolean {
        return box.left <= mx || box.right >= (w - mx) || box.top <= my || box.bottom >= (h - my)
    }

    private data class AnchorMatch(val x: Float, val y: Float, val dist: Float)

    private fun nearestCompositionAnchor(x: Float, y: Float, allowCenter: Boolean): AnchorMatch {
        val anchors = if (allowCenter) {
            arrayOf(
                0.333f to 0.333f,
                0.667f to 0.333f,
                0.333f to 0.667f,
                0.667f to 0.667f,
                0.500f to 0.460f // symmetrical centered composition
            )
        } else {
            arrayOf(
                0.333f to 0.333f,
                0.667f to 0.333f,
                0.333f to 0.667f,
                0.667f to 0.667f
            )
        }
        var bestX = 0.5f
        var bestY = 0.5f
        var bestDist = Float.MAX_VALUE
        for ((ax, ay) in anchors) {
            val d = hypot((x - ax).toDouble(), (y - ay).toDouble()).toFloat()
            if (d < bestDist) {
                bestDist = d
                bestX = ax
                bestY = ay
            }
        }
        return AnchorMatch(bestX, bestY, bestDist)
    }

    /**
     * Directional check (SPEC §5.4): turning phone left moves subject right in the frame.
     */
    private fun directionHint(
        subjX: Float,
        subjY: Float,
        targetX: Float,
        targetY: Float,
        isFront: Boolean
    ): String {
        val dx = targetX - subjX // > 0 means subject needs to move right in frame -> turn phone left
        val dy = targetY - subjY // > 0 means subject needs to move down in frame -> tilt phone up
        return if (abs(dx) >= abs(dy)) {
            if (abs(dx) < 0.045f) return ""
            val pointLeft = if (isFront) dx < 0f else dx > 0f
            if (pointLeft) "Point a little left" else "Point a little right"
        } else {
            if (abs(dy) < 0.045f) return ""
            if (dy > 0f) "Tilt slightly up" else "Tilt slightly down"
        }
    }

    private fun directionToCenterBoxHint(box: Rect, w: Int, h: Int, isFront: Boolean): String {
        val marginX = w * 0.02f
        val marginY = h * 0.02f
        val cutLeft = box.left <= marginX
        val cutRight = box.right >= (w - marginX)
        val cutTop = box.top <= marginY
        val cutBottom = box.bottom >= (h - marginY)
        return when {
            cutLeft && !cutRight -> if (isFront) "Point a little right" else "Point a little left"
            cutRight && !cutLeft -> if (isFront) "Point a little left" else "Point a little right"
            cutTop && !cutBottom -> "Tilt slightly up"
            cutBottom && !cutTop -> "Tilt slightly down"
            else -> "Step back slightly"
        }
    }

    private fun pickShortHint(
        compEval: CompositionEval,
        breakdown: SceneryScoreBreakdown,
        totalScore: Int,
        metrics: PixelMetrics
    ): String {
        if (compEval.hint.isNotEmpty() && (compEval.hasCutFace || breakdown.composition < 30)) {
            return compEval.hint
        }
        if (breakdown.level < 10) {
            return if (isFlatLay) "Center overhead bubble" else "Level horizon"
        }
        if (breakdown.exposure < 12) {
            return if (metrics.clippedFrac > 0.06f) "Lower EV slightly" else "Tap subject for EV"
        }
        if (breakdown.sharpness < 14) {
            return "Tap subject to focus"
        }
        if (totalScore < ARM_SCORE_THRESHOLD && compEval.hint.isNotEmpty()) {
            return compEval.hint
        }
        return ""
    }

    private fun resetHoldLocked() {
        holdStartMs = 0L
    }

    private fun refreshArmingStateLocked(nowMs: Long): Boolean {
        if (!analyzerEnabled) {
            state = AutoShutterState.OFF
            latestAnalysis = latestAnalysis.copy(state = state, armProgress = 0f, isSteady = isSteady)
            return false
        }

        if (!autoShutterEnabled) {
            holdStartMs = 0L
            state = AutoShutterState.SEARCHING
            latestAnalysis = latestAnalysis.copy(state = state, armProgress = 0f, isSteady = isSteady)
            return false
        }

        // Post-shot 3s cooldown + required scene change
        if (state == AutoShutterState.FIRED || state == AutoShutterState.COOLDOWN) {
            state = AutoShutterState.COOLDOWN
            val cooldownDone = (nowMs - firedAtMs) >= POST_SHOT_COOLDOWN_MS
            if (!cooldownDone || !sceneChangedSinceShot) {
                holdStartMs = 0L
                val waitHint = if (!cooldownDone) "Saved • Wait..." else "Reframe for next shot"
                latestAnalysis = latestAnalysis.copy(
                    state = AutoShutterState.COOLDOWN,
                    armProgress = 0f,
                    isSteady = isSteady,
                    waitingSceneChange = !sceneChangedSinceShot,
                    hint = if (latestAnalysis.hasCutFace) latestAnalysis.hint else waitHint
                )
                return false
            }
            state = AutoShutterState.SEARCHING
        }

        if (captureBlocked || latestAnalysis.hasCutFace) {
            holdStartMs = 0L
            state = AutoShutterState.SEARCHING
            latestAnalysis = latestAnalysis.copy(state = state, armProgress = 0f, isSteady = isSteady)
            return false
        }

        val score = latestAnalysis.totalScore
        if (state == AutoShutterState.ARMING) {
            if (score < CANCEL_SCORE_THRESHOLD) {
                holdStartMs = 0L
                state = AutoShutterState.SEARCHING
                latestAnalysis = latestAnalysis.copy(state = state, armProgress = 0f, isSteady = isSteady)
                return false
            }
        } else {
            if (score < ARM_SCORE_THRESHOLD) {
                holdStartMs = 0L
                state = AutoShutterState.SEARCHING
                latestAnalysis = latestAnalysis.copy(state = state, armProgress = 0f, isSteady = isSteady)
                return false
            }
            state = AutoShutterState.ARMING
            holdStartMs = 0L
        }

        // Phone must stay steady for full 1.5s; any jolt resets timer
        if (!isSteady) {
            holdStartMs = 0L
            latestAnalysis = latestAnalysis.copy(
                state = AutoShutterState.ARMING,
                armProgress = 0f,
                isSteady = false,
                hint = "Hold steady"
            )
            return false
        }

        if (holdStartMs == 0L) {
            holdStartMs = nowMs
        }
        val elapsed = (nowMs - holdStartMs).coerceAtLeast(0L)
        val progress = (elapsed.toFloat() / HOLD_DURATION_MS.toFloat()).coerceIn(0f, 1f)
        if (elapsed >= HOLD_DURATION_MS) {
            state = AutoShutterState.FIRED
            firedAtMs = nowMs
            holdStartMs = 0L
            shotGrid = prevGrid?.copyOf()
            shotLabel = latestAnalysis.sceneLabel
            shotSubjectX = latestSubjectX
            shotSubjectY = latestSubjectY
            sceneChangedSinceShot = false
            latestAnalysis = latestAnalysis.copy(
                state = AutoShutterState.FIRED,
                armProgress = 1f,
                isSteady = true,
                waitingSceneChange = true,
                hint = "Shot captured"
            )
            return true
        }

        latestAnalysis = latestAnalysis.copy(
            state = AutoShutterState.ARMING,
            armProgress = progress,
            isSteady = true,
            hint = "Framing... Hold steady"
        )
        return false
    }

    private fun emitCurrentAnalysis() {
        val snapshot = synchronized(stateLock) { latestAnalysis }
        onAnalysisUpdated(snapshot)
    }
}

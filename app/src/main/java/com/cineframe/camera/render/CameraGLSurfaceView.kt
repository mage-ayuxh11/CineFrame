package com.cineframe.camera.render

import android.content.Context
import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.GLES11Ext
import android.opengl.GLES30
import android.opengl.GLES32
import android.opengl.GLSurfaceView
import android.opengl.Matrix
import android.os.SystemClock
import android.util.Log
import com.cineframe.camera.processing.ColorGradeEngine
import com.cineframe.camera.processing.ColorGradeParams
import com.cineframe.camera.processing.CubeLutData
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10
import kotlin.math.max
import kotlin.math.roundToInt

data class ReadbackFrame(
    val rgbaBytes: ByteArray,
    val width: Int,
    val height: Int,
    val deviceRotationDegrees: Int,
    val isFrontCamera: Boolean,
    val timestampMs: Long
)

data class RgbHistogram(
    val rBins: FloatArray,
    val gBins: FloatArray,
    val bBins: FloatArray
)

class CameraGLSurfaceView(
    context: Context,
    private val onSurfaceTextureReady: (SurfaceTexture) -> Unit
) : GLSurfaceView(context) {

    private val renderer = CameraGLRenderer(
        requestRenderCallback = { requestRender() },
        onSurfaceTextureReady = { st -> post { onSurfaceTextureReady(st) } }
    )

    init {
        setEGLContextClientVersion(3)
        setRenderer(renderer)
        renderMode = RENDERMODE_WHEN_DIRTY
    }

    fun updatePreviewGeometry(bufferWidth: Int, bufferHeight: Int, sensorOrientation: Int) {
        queueEvent {
            renderer.setPreviewGeometry(bufferWidth, bufferHeight, sensorOrientation)
        }
    }

    fun updateVisualState(
        grade: ColorGradeParams,
        cubeLut: CubeLutData?,
        distortionK: Float,
        peakingEnabled: Boolean,
        zebrasEnabled: Boolean,
        falseColorEnabled: Boolean,
        zebraThreshold: Float,
        peakingR: Float,
        peakingG: Float,
        peakingB: Float
    ) {
        var flags = 0
        if (peakingEnabled) flags = flags or PassthroughShader.ASSIST_PEAKING
        if (zebrasEnabled) flags = flags or PassthroughShader.ASSIST_ZEBRAS
        if (falseColorEnabled) flags = flags or PassthroughShader.ASSIST_FALSE_COLOR
        queueEvent {
            renderer.setVisualState(grade, cubeLut, distortionK, flags, zebraThreshold, peakingR, peakingG, peakingB)
        }
    }

    fun setAutoFrameEnabled(enabled: Boolean) {
        queueEvent { renderer.setAutoFrameEnabled(enabled) }
    }

    fun setHistogramEnabled(enabled: Boolean) {
        queueEvent { renderer.setHistogramEnabled(enabled) }
    }

    fun setFrontCamera(isFront: Boolean) {
        queueEvent { renderer.setFrontCamera(isFront) }
    }

    fun setDeviceRotation(degrees: Int) {
        queueEvent { renderer.setDeviceRotation(degrees) }
    }

    fun setDisplayRotation(degrees: Int) {
        queueEvent { renderer.setDisplayRotation(degrees) }
    }

    fun setOnReadbackFrameListener(listener: ((ReadbackFrame, onDone: () -> Unit) -> Unit)?) {
        queueEvent { renderer.setOnReadbackFrameListener(listener) }
    }

    fun setOnHistogramListener(listener: ((RgbHistogram) -> Unit)?) {
        queueEvent { renderer.setOnHistogramListener(listener) }
    }

    fun setOnFpsListener(listener: ((Int) -> Unit)?) {
        queueEvent { renderer.setOnFpsListener(listener) }
    }

    fun beginLensTransition(generation: Int) {
        queueEvent { renderer.beginLensTransition(generation) }
    }

    fun markNewSessionStarted(generation: Int) {
        queueEvent { renderer.markNewSessionStarted(generation) }
    }

    override fun onPause() {
        queueEvent { renderer.release() }
        super.onPause()
    }
}

private enum class VeilState {
    LIVE,
    DIMMING,
    WAITING_NEW_FRAME,
    REVEALING
}

private class CameraGLRenderer(
    private val requestRenderCallback: () -> Unit,
    private val onSurfaceTextureReady: (SurfaceTexture) -> Unit
) : GLSurfaceView.Renderer {

    private val shader = PassthroughShader()
    private val stMatrix = FloatArray(16).also { Matrix.setIdentityM(it, 0) }
    private val frameAvailable = AtomicBoolean(false)

    private var oesTextureId: Int = 0
    private var lutTextureId: Int = 0
    private var uploadedLutId: String? = null
    private var uploadedLutSize: Int = 0
    private var pendingCubeLut: CubeLutData? = null
    private var lutDirty: Boolean = false

    private var surfaceTexture: SurfaceTexture? = null
    private var hasFirstFrame: Boolean = false

    private var viewWidth: Int = 1
    private var viewHeight: Int = 1
    private var texelX: Float = 1f / 1080f
    private var texelY: Float = 1f / 1440f
    private var uprightCamWidth: Int = 3
    private var uprightCamHeight: Int = 4
    private var naturalPortraitWidth: Int = 3
    private var naturalPortraitHeight: Int = 4
    private var pendingUprightWidth: Int? = null
    private var pendingUprightHeight: Int? = null
    private var scaleX: Float = 1f
    private var scaleY: Float = 1f

    private var activeGrade: ColorGradeParams = ColorGradeEngine.BUILTIN_PRESETS.first()
    private var distortionK: Float = 0f
    private var assistFlags: Int = 0
    private var zebraThreshold: Float = 0.85f
    private var peakingR: Float = 1f
    private var peakingG: Float = 0.15f
    private var peakingB: Float = 0.15f
    private var verifyDrawNextFrame: Boolean = false

    private var fpsListener: ((Int) -> Unit)? = null
    private var fpsFrameCount: Int = 0
    private var fpsWindowStartMs: Long = 0L

    private var veilState = VeilState.LIVE
    private var stateStartMs: Long = 0L
    private var transitionBeginMs: Long = 0L
    private var brightness: Float = 1f
    private var revealStartBrightness: Float = 0.15f
    private var expectedGeneration: Int = 0
    private var sessionAccepted: Boolean = true

    // Async 480x360 ungraded FBO + double-buffered PBO readback
    private var autoFrameEnabled: Boolean = false
    private var isFrontCamera: Boolean = false
    private var deviceRotationDegrees: Int = 0
    private var displayRotationDegrees: Int = 0
    private var readbackListener: ((ReadbackFrame, onDone: () -> Unit) -> Unit)? = null
    private val readbackInFlight = AtomicBoolean(false)
    private var readbackFboId: Int = 0
    private var readbackTexId: Int = 0
    private val readbackPboIds = IntArray(2)
    private var readbackPboIndex: Int = 0
    private var readbackPboPendingMap: Boolean = false
    private var allocReadbackW: Int = 0
    private var allocReadbackH: Int = 0
    private var lastReadbackTriggerMs: Long = 0L
    private var readbackLogCount: Int = 0

    // Graded preview live RGB histogram (64x64 FBO + PBO, runs only while visible)
    private var histogramEnabled: Boolean = false
    private var histogramListener: ((RgbHistogram) -> Unit)? = null
    private var histFboId: Int = 0
    private var histTexId: Int = 0
    private var histPboId: Int = 0
    private var histPboPendingMap: Boolean = false
    private var lastHistTriggerMs: Long = 0L
    private val histBytes = ByteArray(HIST_SIZE * HIST_SIZE * 4)

    override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
        GLES32.glClearColor(0f, 0f, 0f, 1f)
        GLES32.glDisable(GLES32.GL_CULL_FACE)
        GLES32.glPixelStorei(GLES32.GL_PACK_ALIGNMENT, 4)
        shader.init()

        val textures = IntArray(1)
        GLES32.glGenTextures(1, textures, 0)
        oesTextureId = textures[0]

        GLES32.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTextureId)
        GLES32.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES32.GL_TEXTURE_MIN_FILTER, GLES32.GL_LINEAR)
        GLES32.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES32.GL_TEXTURE_MAG_FILTER, GLES32.GL_LINEAR)
        GLES32.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES32.GL_TEXTURE_WRAP_S, GLES32.GL_CLAMP_TO_EDGE)
        GLES32.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES32.GL_TEXTURE_WRAP_T, GLES32.GL_CLAMP_TO_EDGE)
        GLES32.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, 0)

        lutTextureId = 0
        uploadedLutId = null
        uploadedLutSize = 0
        if (pendingCubeLut != null) lutDirty = true

        readbackFboId = 0
        readbackTexId = 0
        readbackPboIds[0] = 0
        readbackPboIds[1] = 0
        readbackPboPendingMap = false
        allocReadbackW = 0
        allocReadbackH = 0
        readbackInFlight.set(false)

        histFboId = 0
        histTexId = 0
        histPboId = 0
        histPboPendingMap = false

        surfaceTexture?.release()
        hasFirstFrame = false
        frameAvailable.set(false)
        veilState = VeilState.LIVE
        brightness = 1f
        sessionAccepted = true

        val st = SurfaceTexture(oesTextureId)
        st.setOnFrameAvailableListener {
            frameAvailable.set(true)
            requestRenderCallback()
        }
        surfaceTexture = st
        PassthroughShader.checkGlError("onSurfaceCreated")
        onSurfaceTextureReady(st)
    }

    override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
        viewWidth = width.coerceAtLeast(1)
        viewHeight = height.coerceAtLeast(1)
        GLES32.glViewport(0, 0, viewWidth, viewHeight)
        recomputeFitScale()
    }

    fun setVisualState(
        grade: ColorGradeParams,
        cubeLut: CubeLutData?,
        distortion: Float,
        assistMask: Int,
        zebra: Float,
        pR: Float,
        pG: Float,
        pB: Float
    ) {
        activeGrade = grade
        if (cubeLut?.id != uploadedLutId) {
            pendingCubeLut = cubeLut
            lutDirty = true
        }
        if (assistFlags != assistMask || lutDirty) {
            verifyDrawNextFrame = true
        }
        distortionK = distortion
        assistFlags = assistMask
        zebraThreshold = zebra
        peakingR = pR
        peakingG = pG
        peakingB = pB
        requestRenderCallback()
    }

    fun setAutoFrameEnabled(enabled: Boolean) {
        if (autoFrameEnabled == enabled) return
        autoFrameEnabled = enabled
        if (!enabled) {
            readbackPboPendingMap = false
            readbackInFlight.set(false)
        } else {
            lastReadbackTriggerMs = 0L
        }
    }

    fun setHistogramEnabled(enabled: Boolean) {
        if (histogramEnabled == enabled) return
        histogramEnabled = enabled
        if (!enabled) {
            histPboPendingMap = false
        } else {
            lastHistTriggerMs = 0L
        }
    }

    fun setFrontCamera(isFront: Boolean) {
        isFrontCamera = isFront
    }

    fun setDeviceRotation(degrees: Int) {
        deviceRotationDegrees = degrees
    }

    fun setDisplayRotation(degrees: Int) {
        val normalized = ((degrees % 360) + 360) % 360
        if (displayRotationDegrees == normalized) return
        displayRotationDegrees = normalized
        applyOrientationToDimensions()
        requestRenderCallback()
    }

    fun setOnReadbackFrameListener(listener: ((ReadbackFrame, onDone: () -> Unit) -> Unit)?) {
        readbackListener = listener
    }

    fun setOnHistogramListener(listener: ((RgbHistogram) -> Unit)?) {
        histogramListener = listener
    }

    fun setOnFpsListener(listener: ((Int) -> Unit)?) {
        fpsListener = listener
    }

    fun beginLensTransition(generation: Int) {
        expectedGeneration = generation
        if (!hasFirstFrame) return
        val now = SystemClock.uptimeMillis()
        if (veilState == VeilState.LIVE || veilState == VeilState.REVEALING) {
            veilState = VeilState.DIMMING
            stateStartMs = now
        }
        transitionBeginMs = now
        sessionAccepted = false
        requestRenderCallback()
    }

    fun markNewSessionStarted(generation: Int) {
        if (generation < expectedGeneration) return
        sessionAccepted = true
        requestRenderCallback()
    }

    private fun syncLutTextureIfNeeded() {
        if (!lutDirty) return
        lutDirty = false
        val lut = pendingCubeLut
        if (lut == null) {
            if (lutTextureId != 0) {
                GLES32.glDeleteTextures(1, intArrayOf(lutTextureId), 0)
                lutTextureId = 0
            }
            uploadedLutId = null
            uploadedLutSize = 0
            return
        }

        if (lutTextureId == 0) {
            val ids = IntArray(1)
            GLES32.glGenTextures(1, ids, 0)
            lutTextureId = ids[0]
        }

        val buf = lut.toRgbaStripBuffer()
        val n = lut.size
        GLES32.glBindTexture(GLES32.GL_TEXTURE_2D, lutTextureId)
        GLES32.glTexParameteri(GLES32.GL_TEXTURE_2D, GLES32.GL_TEXTURE_MIN_FILTER, GLES32.GL_LINEAR)
        GLES32.glTexParameteri(GLES32.GL_TEXTURE_2D, GLES32.GL_TEXTURE_MAG_FILTER, GLES32.GL_LINEAR)
        GLES32.glTexParameteri(GLES32.GL_TEXTURE_2D, GLES32.GL_TEXTURE_WRAP_S, GLES32.GL_CLAMP_TO_EDGE)
        GLES32.glTexParameteri(GLES32.GL_TEXTURE_2D, GLES32.GL_TEXTURE_WRAP_T, GLES32.GL_CLAMP_TO_EDGE)
        GLES32.glTexImage2D(
            GLES32.GL_TEXTURE_2D, 0, GLES30.GL_RGBA8,
            n * n, n, 0,
            GLES32.GL_RGBA, GLES32.GL_UNSIGNED_BYTE, buf
        )
        GLES32.glBindTexture(GLES32.GL_TEXTURE_2D, 0)
        uploadedLutId = lut.id
        uploadedLutSize = n
        PassthroughShader.checkGlError("syncLutTexture")
    }

    override fun onDrawFrame(gl: GL10?) {
        GLES32.glClear(GLES32.GL_COLOR_BUFFER_BIT)
        val st = surfaceTexture ?: return
        val now = SystemClock.uptimeMillis()

        syncLutTextureIfNeeded()

        if (!sessionAccepted && (now - transitionBeginMs) > 900L) {
            sessionAccepted = true
        }

        if (frameAvailable.compareAndSet(true, false)) {
            try {
                st.updateTexImage()
                st.getTransformMatrix(stMatrix)
                hasFirstFrame = true

                // Measure live camera frame rate for top status pill
                if (fpsWindowStartMs == 0L) {
                    fpsWindowStartMs = now
                    fpsFrameCount = 0
                }
                fpsFrameCount++
                val fpsElapsed = now - fpsWindowStartMs
                if (fpsElapsed >= 500L) {
                    val fps = ((fpsFrameCount * 1000f) / fpsElapsed.toFloat()).roundToInt().coerceIn(1, 120)
                    fpsWindowStartMs = now
                    fpsFrameCount = 0
                    fpsListener?.invoke(fps)
                }

                if (sessionAccepted) {
                    val pw = pendingUprightWidth
                    val ph = pendingUprightHeight
                    if (pw != null && ph != null) {
                        naturalPortraitWidth = pw
                        naturalPortraitHeight = ph
                        pendingUprightWidth = null
                        pendingUprightHeight = null
                        applyOrientationToDimensions()
                    }

                    if (veilState == VeilState.DIMMING || veilState == VeilState.WAITING_NEW_FRAME) {
                        veilState = VeilState.REVEALING
                        stateStartMs = now
                        revealStartBrightness = brightness.coerceAtMost(0.4f)
                    }
                }
            } catch (_: Exception) {
                return
            }
        }

        when (veilState) {
            VeilState.DIMMING -> {
                val t = ((now - stateStartMs) / 70f).coerceIn(0f, 1f)
                brightness = 1f - 0.85f * t
                if (t >= 1f) {
                    brightness = 0.15f
                    veilState = VeilState.WAITING_NEW_FRAME
                } else {
                    requestRenderCallback()
                }
            }
            VeilState.WAITING_NEW_FRAME -> {
                brightness = 0.15f
                if (sessionAccepted && (now - transitionBeginMs) > 350L) {
                    veilState = VeilState.REVEALING
                    stateStartMs = now
                    revealStartBrightness = brightness
                    requestRenderCallback()
                }
            }
            VeilState.REVEALING -> {
                val t = ((now - stateStartMs) / 115f).coerceIn(0f, 1f)
                val eased = 1f - (1f - t) * (1f - t)
                brightness = revealStartBrightness + (1f - revealStartBrightness) * eased
                if (t >= 1f) {
                    brightness = 1f
                    veilState = VeilState.LIVE
                } else {
                    requestRenderCallback()
                }
            }
            VeilState.LIVE -> {
                brightness = 1f
            }
        }

        if (!hasFirstFrame) return

        // 1. Main screen graded preview
        GLES32.glBindFramebuffer(GLES32.GL_FRAMEBUFFER, 0)
        GLES32.glViewport(0, 0, viewWidth, viewHeight)
        shader.draw(
            oesTextureId = oesTextureId,
            lutTextureId = lutTextureId,
            lutSize = uploadedLutSize,
            stMatrix = stMatrix,
            scaleX = scaleX,
            scaleY = scaleY,
            flipX = 1f,
            flipY = 1f,
            displayRotationDegrees = displayRotationDegrees,
            enableGrading = true,
            brightness = brightness,
            distortionK = distortionK,
            texelX = texelX,
            texelY = texelY,
            grade = activeGrade,
            assistFlags = assistFlags,
            zebraThreshold = zebraThreshold,
            peakingR = peakingR,
            peakingG = peakingG,
            peakingB = peakingB
        )
        if (verifyDrawNextFrame) {
            verifyDrawNextFrame = false
            val err = PassthroughShader.checkGlError("draw(assist=$assistFlags,hasLut=${uploadedLutSize >= 2})")
            Log.i(TAG, "preview draw assist=$assistFlags hasLut=${uploadedLutSize >= 2} glErr=0x${Integer.toHexString(err)}")
        }

        // 2. Async ungraded 480x360 FBO+PBO readback (only when Auto-Frame is on)
        if (autoFrameEnabled && sessionAccepted) {
            processUngradedReadback(now)
        }

        // 3. Live graded preview RGB histogram (only while visible)
        if (histogramEnabled && sessionAccepted) {
            processGradedHistogram(now)
        }
    }

    private fun processUngradedReadback(now: Long) {
        if (readbackPboPendingMap) {
            readbackPboPendingMap = false
            val tMap0 = SystemClock.uptimeMillis()
            val byteCount = allocReadbackW * allocReadbackH * 4
            GLES32.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, readbackPboIds[readbackPboIndex])
            val mapped = GLES30.glMapBufferRange(
                GLES30.GL_PIXEL_PACK_BUFFER,
                0,
                byteCount,
                GLES30.GL_MAP_READ_BIT
            ) as? ByteBuffer
            var outBytes: ByteArray? = null
            if (mapped != null) {
                outBytes = ByteArray(byteCount)
                mapped.position(0)
                mapped.get(outBytes, 0, byteCount)
            }
            GLES30.glUnmapBuffer(GLES30.GL_PIXEL_PACK_BUFFER)
            GLES32.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, 0)
            readbackPboIndex = 1 - readbackPboIndex
            val mapMs = SystemClock.uptimeMillis() - tMap0

            if (outBytes != null) {
                if (readbackLogCount < 5 || readbackLogCount % 20 == 0) {
                    val err = PassthroughShader.checkGlError("readback.map")
                    Log.i(
                        TAG,
                        "ungraded readback ${allocReadbackW}x${allocReadbackH} map=${mapMs}ms rot=$deviceRotationDegrees front=$isFrontCamera glErr=0x${Integer.toHexString(err)}"
                    )
                }
                readbackLogCount++
                val listener = readbackListener
                if (listener != null) {
                    readbackInFlight.set(true)
                    val frame = ReadbackFrame(
                        rgbaBytes = outBytes,
                        width = allocReadbackW,
                        height = allocReadbackH,
                        deviceRotationDegrees = deviceRotationDegrees,
                        isFrontCamera = isFrontCamera,
                        timestampMs = now
                    )
                    listener(frame) {
                        readbackInFlight.set(false)
                    }
                }
            }
        }

        if (!readbackInFlight.get() && (now - lastReadbackTriggerMs) >= READBACK_INTERVAL_MS) {
            val (targetW, targetH) = computeReadbackSize(uprightCamWidth, uprightCamHeight)
            if (!ensureReadbackResources(targetW, targetH)) return

            GLES32.glBindFramebuffer(GLES32.GL_FRAMEBUFFER, readbackFboId)
            GLES32.glViewport(0, 0, allocReadbackW, allocReadbackH)
            // flipY=-1 so glReadPixels row 0 matches top of upright image; flipX=-1 un-mirrors selfie
            shader.draw(
                oesTextureId = oesTextureId,
                lutTextureId = 0,
                lutSize = 0,
                stMatrix = stMatrix,
                scaleX = 1f,
                scaleY = 1f,
                flipX = if (isFrontCamera) -1f else 1f,
                flipY = -1f,
                displayRotationDegrees = displayRotationDegrees,
                enableGrading = false,
                brightness = 1f,
                distortionK = 0f,
                texelX = texelX,
                texelY = texelY,
                grade = activeGrade,
                assistFlags = 0,
                zebraThreshold = zebraThreshold,
                peakingR = peakingR,
                peakingG = peakingG,
                peakingB = peakingB
            )
            GLES32.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, readbackPboIds[readbackPboIndex])
            GLES30.glReadPixels(0, 0, allocReadbackW, allocReadbackH, GLES32.GL_RGBA, GLES32.GL_UNSIGNED_BYTE, 0)
            GLES32.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, 0)
            GLES32.glBindFramebuffer(GLES32.GL_FRAMEBUFFER, 0)
            GLES32.glViewport(0, 0, viewWidth, viewHeight)

            readbackPboPendingMap = true
            lastReadbackTriggerMs = now
        }
    }

    private fun processGradedHistogram(now: Long) {
        if (histPboPendingMap) {
            histPboPendingMap = false
            val byteCount = HIST_SIZE * HIST_SIZE * 4
            GLES32.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, histPboId)
            val mapped = GLES30.glMapBufferRange(
                GLES30.GL_PIXEL_PACK_BUFFER,
                0,
                byteCount,
                GLES30.GL_MAP_READ_BIT
            ) as? ByteBuffer
            var hasData = false
            if (mapped != null) {
                mapped.position(0)
                mapped.get(histBytes, 0, byteCount)
                hasData = true
            }
            GLES30.glUnmapBuffer(GLES30.GL_PIXEL_PACK_BUFFER)
            GLES32.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, 0)

            if (hasData) {
                val histogram = computeRgbHistogram(histBytes)
                histogramListener?.invoke(histogram)
            }
        }

        if ((now - lastHistTriggerMs) >= HIST_INTERVAL_MS) {
            if (!ensureHistogramResources()) return
            GLES32.glBindFramebuffer(GLES32.GL_FRAMEBUFFER, histFboId)
            GLES32.glViewport(0, 0, HIST_SIZE, HIST_SIZE)
            shader.draw(
                oesTextureId = oesTextureId,
                lutTextureId = lutTextureId,
                lutSize = uploadedLutSize,
                stMatrix = stMatrix,
                scaleX = 1f,
                scaleY = 1f,
                flipX = 1f,
                flipY = -1f,
                displayRotationDegrees = displayRotationDegrees,
                enableGrading = true,
                brightness = 1f,
                distortionK = distortionK,
                texelX = texelX,
                texelY = texelY,
                grade = activeGrade,
                assistFlags = 0,
                zebraThreshold = zebraThreshold,
                peakingR = peakingR,
                peakingG = peakingG,
                peakingB = peakingB
            )
            GLES32.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, histPboId)
            GLES30.glReadPixels(0, 0, HIST_SIZE, HIST_SIZE, GLES32.GL_RGBA, GLES32.GL_UNSIGNED_BYTE, 0)
            GLES32.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, 0)
            GLES32.glBindFramebuffer(GLES32.GL_FRAMEBUFFER, 0)
            GLES32.glViewport(0, 0, viewWidth, viewHeight)

            histPboPendingMap = true
            lastHistTriggerMs = now
        }
    }

    private fun computeRgbHistogram(rgba: ByteArray): RgbHistogram {
        val bins = HIST_BINS
        val rCnt = IntArray(bins)
        val gCnt = IntArray(bins)
        val bCnt = IntArray(bins)
        var i = 0
        while (i + 3 < rgba.size) {
            val r = rgba[i].toInt() and 0xFF
            val g = rgba[i + 1].toInt() and 0xFF
            val b = rgba[i + 2].toInt() and 0xFF
            rCnt[r shr 2]++
            gCnt[g shr 2]++
            bCnt[b shr 2]++
            i += 4
        }
        var maxPeak = 1
        for (k in 0 until bins) {
            if (rCnt[k] > maxPeak) maxPeak = rCnt[k]
            if (gCnt[k] > maxPeak) maxPeak = gCnt[k]
            if (bCnt[k] > maxPeak) maxPeak = bCnt[k]
        }
        val invPeak = 1f / maxPeak.toFloat()
        return RgbHistogram(
            rBins = FloatArray(bins) { (rCnt[it] * invPeak).coerceIn(0f, 1f) },
            gBins = FloatArray(bins) { (gCnt[it] * invPeak).coerceIn(0f, 1f) },
            bBins = FloatArray(bins) { (bCnt[it] * invPeak).coerceIn(0f, 1f) }
        )
    }

    private fun computeReadbackSize(uprightW: Int, uprightH: Int): Pair<Int, Int> {
        val uw = uprightW.coerceAtLeast(1)
        val uh = uprightH.coerceAtLeast(1)
        return if (uw >= uh) {
            val h = (((480f * uh / uw).roundToInt() / 4) * 4).coerceIn(120, 480)
            480 to h
        } else {
            val w = (((480f * uw / uh).roundToInt() / 4) * 4).coerceIn(120, 480)
            w to 480
        }
    }

    private fun ensureReadbackResources(w: Int, h: Int): Boolean {
        if (readbackFboId != 0 && allocReadbackW == w && allocReadbackH == h) return true
        releaseReadbackResources()

        val fbos = IntArray(1)
        val texs = IntArray(1)
        GLES32.glGenFramebuffers(1, fbos, 0)
        GLES32.glGenTextures(1, texs, 0)
        GLES32.glGenBuffers(2, readbackPboIds, 0)

        readbackFboId = fbos[0]
        readbackTexId = texs[0]

        GLES32.glBindTexture(GLES32.GL_TEXTURE_2D, readbackTexId)
        GLES32.glTexParameteri(GLES32.GL_TEXTURE_2D, GLES32.GL_TEXTURE_MIN_FILTER, GLES32.GL_LINEAR)
        GLES32.glTexParameteri(GLES32.GL_TEXTURE_2D, GLES32.GL_TEXTURE_MAG_FILTER, GLES32.GL_LINEAR)
        GLES32.glTexParameteri(GLES32.GL_TEXTURE_2D, GLES32.GL_TEXTURE_WRAP_S, GLES32.GL_CLAMP_TO_EDGE)
        GLES32.glTexParameteri(GLES32.GL_TEXTURE_2D, GLES32.GL_TEXTURE_WRAP_T, GLES32.GL_CLAMP_TO_EDGE)
        GLES32.glTexImage2D(
            GLES32.GL_TEXTURE_2D, 0, GLES30.GL_RGBA8,
            w, h, 0, GLES32.GL_RGBA, GLES32.GL_UNSIGNED_BYTE, null
        )

        GLES32.glBindFramebuffer(GLES32.GL_FRAMEBUFFER, readbackFboId)
        GLES32.glFramebufferTexture2D(
            GLES32.GL_FRAMEBUFFER, GLES32.GL_COLOR_ATTACHMENT0,
            GLES32.GL_TEXTURE_2D, readbackTexId, 0
        )
        val status = GLES32.glCheckFramebufferStatus(GLES32.GL_FRAMEBUFFER)
        GLES32.glBindFramebuffer(GLES32.GL_FRAMEBUFFER, 0)
        GLES32.glBindTexture(GLES32.GL_TEXTURE_2D, 0)

        val byteCount = w * h * 4
        for (i in 0..1) {
            GLES32.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, readbackPboIds[i])
            GLES32.glBufferData(GLES30.GL_PIXEL_PACK_BUFFER, byteCount, null, GLES30.GL_STREAM_READ)
        }
        GLES32.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, 0)

        if (status != GLES32.GL_FRAMEBUFFER_COMPLETE) {
            Log.e(TAG, "Readback FBO incomplete: 0x${Integer.toHexString(status)}")
            releaseReadbackResources()
            return false
        }
        allocReadbackW = w
        allocReadbackH = h
        readbackPboIndex = 0
        readbackPboPendingMap = false
        PassthroughShader.checkGlError("ensureReadbackResources")
        return true
    }

    private fun ensureHistogramResources(): Boolean {
        if (histFboId != 0) return true
        val fbos = IntArray(1)
        val texs = IntArray(1)
        val pbos = IntArray(1)
        GLES32.glGenFramebuffers(1, fbos, 0)
        GLES32.glGenTextures(1, texs, 0)
        GLES32.glGenBuffers(1, pbos, 0)

        histFboId = fbos[0]
        histTexId = texs[0]
        histPboId = pbos[0]

        GLES32.glBindTexture(GLES32.GL_TEXTURE_2D, histTexId)
        GLES32.glTexParameteri(GLES32.GL_TEXTURE_2D, GLES32.GL_TEXTURE_MIN_FILTER, GLES32.GL_LINEAR)
        GLES32.glTexParameteri(GLES32.GL_TEXTURE_2D, GLES32.GL_TEXTURE_MAG_FILTER, GLES32.GL_LINEAR)
        GLES32.glTexImage2D(
            GLES32.GL_TEXTURE_2D, 0, GLES30.GL_RGBA8,
            HIST_SIZE, HIST_SIZE, 0, GLES32.GL_RGBA, GLES32.GL_UNSIGNED_BYTE, null
        )

        GLES32.glBindFramebuffer(GLES32.GL_FRAMEBUFFER, histFboId)
        GLES32.glFramebufferTexture2D(
            GLES32.GL_FRAMEBUFFER, GLES32.GL_COLOR_ATTACHMENT0,
            GLES32.GL_TEXTURE_2D, histTexId, 0
        )
        val status = GLES32.glCheckFramebufferStatus(GLES32.GL_FRAMEBUFFER)
        GLES32.glBindFramebuffer(GLES32.GL_FRAMEBUFFER, 0)
        GLES32.glBindTexture(GLES32.GL_TEXTURE_2D, 0)

        GLES32.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, histPboId)
        GLES32.glBufferData(GLES30.GL_PIXEL_PACK_BUFFER, HIST_SIZE * HIST_SIZE * 4, null, GLES30.GL_STREAM_READ)
        GLES32.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, 0)

        if (status != GLES32.GL_FRAMEBUFFER_COMPLETE) {
            Log.e(TAG, "Histogram FBO incomplete: 0x${Integer.toHexString(status)}")
            releaseHistogramResources()
            return false
        }
        histPboPendingMap = false
        PassthroughShader.checkGlError("ensureHistogramResources")
        return true
    }

    private fun releaseReadbackResources() {
        if (readbackFboId != 0) {
            GLES32.glDeleteFramebuffers(1, intArrayOf(readbackFboId), 0)
            readbackFboId = 0
        }
        if (readbackTexId != 0) {
            GLES32.glDeleteTextures(1, intArrayOf(readbackTexId), 0)
            readbackTexId = 0
        }
        if (readbackPboIds[0] != 0 || readbackPboIds[1] != 0) {
            GLES32.glDeleteBuffers(2, readbackPboIds, 0)
            readbackPboIds[0] = 0
            readbackPboIds[1] = 0
        }
        allocReadbackW = 0
        allocReadbackH = 0
        readbackPboPendingMap = false
        readbackInFlight.set(false)
    }

    private fun releaseHistogramResources() {
        if (histFboId != 0) {
            GLES32.glDeleteFramebuffers(1, intArrayOf(histFboId), 0)
            histFboId = 0
        }
        if (histTexId != 0) {
            GLES32.glDeleteTextures(1, intArrayOf(histTexId), 0)
            histTexId = 0
        }
        if (histPboId != 0) {
            GLES32.glDeleteBuffers(1, intArrayOf(histPboId), 0)
            histPboId = 0
        }
        histPboPendingMap = false
    }

    fun setPreviewGeometry(bufferWidth: Int, bufferHeight: Int, sensorOrientation: Int) {
        val targetW: Int
        val targetH: Int
        if (sensorOrientation == 90 || sensorOrientation == 270) {
            targetW = bufferHeight.coerceAtLeast(1)
            targetH = bufferWidth.coerceAtLeast(1)
        } else {
            targetW = bufferWidth.coerceAtLeast(1)
            targetH = bufferHeight.coerceAtLeast(1)
        }

        if (!sessionAccepted || veilState == VeilState.DIMMING || veilState == VeilState.WAITING_NEW_FRAME) {
            pendingUprightWidth = targetW
            pendingUprightHeight = targetH
        } else {
            naturalPortraitWidth = targetW
            naturalPortraitHeight = targetH
            applyOrientationToDimensions()
        }
    }

    private fun applyOrientationToDimensions() {
        if (displayRotationDegrees == 90 || displayRotationDegrees == 270) {
            uprightCamWidth = naturalPortraitHeight.coerceAtLeast(1)
            uprightCamHeight = naturalPortraitWidth.coerceAtLeast(1)
        } else {
            uprightCamWidth = naturalPortraitWidth.coerceAtLeast(1)
            uprightCamHeight = naturalPortraitHeight.coerceAtLeast(1)
        }
        texelX = 1f / uprightCamWidth.toFloat()
        texelY = 1f / uprightCamHeight.toFloat()
        recomputeFitScale()
    }

    private fun recomputeFitScale() {
        val viewRatio = viewWidth.toFloat() / viewHeight.toFloat()
        val camRatio = uprightCamWidth.toFloat() / uprightCamHeight.toFloat()
        if (camRatio > viewRatio) {
            scaleX = 1f
            scaleY = viewRatio / camRatio
        } else {
            scaleX = camRatio / viewRatio
            scaleY = 1f
        }
    }

    fun release() {
        if (EGL14.eglGetCurrentContext() == EGL14.EGL_NO_CONTEXT) return
        releaseReadbackResources()
        releaseHistogramResources()
        shader.release()
        surfaceTexture?.setOnFrameAvailableListener(null)
        surfaceTexture?.release()
        surfaceTexture = null
        if (oesTextureId != 0) {
            GLES32.glDeleteTextures(1, intArrayOf(oesTextureId), 0)
            oesTextureId = 0
        }
        if (lutTextureId != 0) {
            GLES32.glDeleteTextures(1, intArrayOf(lutTextureId), 0)
            lutTextureId = 0
        }
        uploadedLutId = null
        uploadedLutSize = 0
        hasFirstFrame = false
    }

    companion object {
        private const val TAG = "CineGL"
        private const val READBACK_INTERVAL_MS = 350L
        private const val HIST_INTERVAL_MS = 100L
        private const val HIST_SIZE = 64
        private const val HIST_BINS = 64
    }
}

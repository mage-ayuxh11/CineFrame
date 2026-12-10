package com.cineframe.camera.render

import android.content.Context
import android.graphics.SurfaceTexture
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.GLSurfaceView
import android.opengl.Matrix
import android.os.SystemClock
import com.cineframe.camera.processing.ColorGradeEngine
import com.cineframe.camera.processing.ColorGradeParams
import com.cineframe.camera.processing.CubeLutData
import java.util.concurrent.atomic.AtomicBoolean
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10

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
        assistMode: AssistOverlayMode,
        zebraThreshold: Float,
        peakingR: Float,
        peakingG: Float,
        peakingB: Float
    ) {
        queueEvent {
            renderer.setVisualState(grade, cubeLut, distortionK, assistMode, zebraThreshold, peakingR, peakingG, peakingB)
        }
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
    private var texelX: Float = 1f / 1440f
    private var texelY: Float = 1f / 1080f
    private var uprightCamWidth: Int = 3
    private var uprightCamHeight: Int = 4
    private var pendingUprightWidth: Int? = null
    private var pendingUprightHeight: Int? = null
    private var scaleX: Float = 1f
    private var scaleY: Float = 1f

    private var activeGrade: ColorGradeParams = ColorGradeEngine.BUILTIN_PRESETS.first()
    private var distortionK: Float = 0f
    private var assistMode: AssistOverlayMode = AssistOverlayMode.OFF
    private var zebraThreshold: Float = 0.85f
    private var peakingR: Float = 1f
    private var peakingG: Float = 0.15f
    private var peakingB: Float = 0.15f

    private var veilState = VeilState.LIVE
    private var stateStartMs: Long = 0L
    private var transitionBeginMs: Long = 0L
    private var brightness: Float = 1f
    private var revealStartBrightness: Float = 0.15f
    private var expectedGeneration: Int = 0
    private var sessionAccepted: Boolean = true

    override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
        GLES20.glClearColor(0f, 0f, 0f, 1f)
        shader.init()

        val textures = IntArray(1)
        GLES20.glGenTextures(1, textures, 0)
        oesTextureId = textures[0]

        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTextureId)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, 0)

        lutTextureId = 0
        uploadedLutId = null
        uploadedLutSize = 0
        if (pendingCubeLut != null) lutDirty = true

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
        onSurfaceTextureReady(st)
    }

    override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
        viewWidth = width.coerceAtLeast(1)
        viewHeight = height.coerceAtLeast(1)
        GLES20.glViewport(0, 0, viewWidth, viewHeight)
        recomputeFitScale()
    }

    fun setVisualState(
        grade: ColorGradeParams,
        cubeLut: CubeLutData?,
        distortion: Float,
        assist: AssistOverlayMode,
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
        distortionK = distortion
        assistMode = assist
        zebraThreshold = zebra
        peakingR = pR
        peakingG = pG
        peakingB = pB
        requestRenderCallback()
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
                GLES20.glDeleteTextures(1, intArrayOf(lutTextureId), 0)
                lutTextureId = 0
            }
            uploadedLutId = null
            uploadedLutSize = 0
            return
        }

        if (lutTextureId == 0) {
            val ids = IntArray(1)
            GLES20.glGenTextures(1, ids, 0)
            lutTextureId = ids[0]
        }

        val buf = lut.toRgbaStripBuffer()
        val n = lut.size
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, lutTextureId)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexImage2D(
            GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA,
            n * n, n, 0,
            GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, buf
        )
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0)
        uploadedLutId = lut.id
        uploadedLutSize = n
    }

    override fun onDrawFrame(gl: GL10?) {
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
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

                if (sessionAccepted) {
                    val pw = pendingUprightWidth
                    val ph = pendingUprightHeight
                    if (pw != null && ph != null) {
                        uprightCamWidth = pw
                        uprightCamHeight = ph
                        pendingUprightWidth = null
                        pendingUprightHeight = null
                        recomputeFitScale()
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
        shader.draw(
            oesTextureId = oesTextureId,
            lutTextureId = lutTextureId,
            lutSize = uploadedLutSize,
            stMatrix = stMatrix,
            scaleX = scaleX,
            scaleY = scaleY,
            brightness = brightness,
            distortionK = distortionK,
            texelX = texelX,
            texelY = texelY,
            grade = activeGrade,
            assistMode = assistMode,
            zebraThreshold = zebraThreshold,
            peakingR = peakingR,
            peakingG = peakingG,
            peakingB = peakingB
        )
    }

    fun setPreviewGeometry(bufferWidth: Int, bufferHeight: Int, sensorOrientation: Int) {
        texelX = 1f / bufferWidth.coerceAtLeast(1).toFloat()
        texelY = 1f / bufferHeight.coerceAtLeast(1).toFloat()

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
            uprightCamWidth = targetW
            uprightCamHeight = targetH
            recomputeFitScale()
        }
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
        shader.release()
        surfaceTexture?.setOnFrameAvailableListener(null)
        surfaceTexture?.release()
        surfaceTexture = null
        if (oesTextureId != 0) {
            GLES20.glDeleteTextures(1, intArrayOf(oesTextureId), 0)
            oesTextureId = 0
        }
        if (lutTextureId != 0) {
            GLES20.glDeleteTextures(1, intArrayOf(lutTextureId), 0)
            lutTextureId = 0
        }
        uploadedLutId = null
        uploadedLutSize = 0
        hasFirstFrame = false
    }
}

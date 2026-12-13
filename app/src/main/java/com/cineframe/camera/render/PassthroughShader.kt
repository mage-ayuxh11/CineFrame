package com.cineframe.camera.render

import android.opengl.EGL14
import android.opengl.GLES11Ext
import android.opengl.GLES30
import android.opengl.GLES32
import android.util.Log
import com.cineframe.camera.processing.ColorGradeParams
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer

enum class AssistOverlayMode(val code: Int, val label: String) {
    OFF(0, "OFF"),
    PEAKING(1, "PEAK"),
    ZEBRAS(2, "ZEBRA"),
    FALSE_COLOR(3, "FALSE")
}

class PassthroughShader {

    private var programId: Int = 0
    private var dummyLutTexId: Int = 0
    private var posHandle: Int = 0
    private var texHandle: Int = 0
    private var stMatrixHandle: Int = 0
    private var scaleHandle: Int = 0
    private var flipHandle: Int = 0
    private var displayRotHandle: Int = 0
    private var enableGradingHandle: Int = 0
    private var brightnessHandle: Int = 0
    private var distortionHandle: Int = 0
    private var texelSizeHandle: Int = 0
    private var contrastHandle: Int = 0
    private var saturationHandle: Int = 0
    private var warmthHandle: Int = 0
    private var shadowLiftHandle: Int = 0
    private var highlightRollHandle: Int = 0
    private var shadowTintHandle: Int = 0
    private var highlightTintHandle: Int = 0
    private var vignetteHandle: Int = 0
    private var assistFlagsHandle: Int = 0
    private var zebraThresholdHandle: Int = 0
    private var peakingColorHandle: Int = 0
    private var hasLutHandle: Int = 0
    private var lutSizeHandle: Int = 0
    private var lutTexUniformHandle: Int = 0
    private var textureUniformHandle: Int = 0

    private val vertexBuffer: FloatBuffer = createFloatBuffer(
        floatArrayOf(
            -1f, -1f,
             1f, -1f,
            -1f,  1f,
             1f,  1f
        )
    )

    private val texCoordBuffer: FloatBuffer = createFloatBuffer(
        floatArrayOf(
            0f, 0f,
            1f, 0f,
            0f, 1f,
            1f, 1f
        )
    )

    fun init() {
        val eglBound = EGL14.eglGetCurrentContext() != EGL14.EGL_NO_CONTEXT
        val glVersion = GLES32.glGetString(GLES32.GL_VERSION) ?: "unknown"
        Log.i(TAG, "init shader eglBound=$eglBound glVersion=$glVersion")

        val vertexShader = compileShader(GLES32.GL_VERTEX_SHADER, VERTEX_SHADER)
        val fragmentShader = compileShader(GLES32.GL_FRAGMENT_SHADER, FRAGMENT_SHADER)

        programId = GLES32.glCreateProgram().also { prog ->
            GLES32.glAttachShader(prog, vertexShader)
            GLES32.glAttachShader(prog, fragmentShader)
            GLES32.glLinkProgram(prog)
            val linkStatus = IntArray(1)
            GLES32.glGetProgramiv(prog, GLES32.GL_LINK_STATUS, linkStatus, 0)
            if (linkStatus[0] == 0) {
                val err = GLES32.glGetProgramInfoLog(prog)
                GLES32.glDeleteProgram(prog)
                throw RuntimeException("Shader link failed: $err")
            }
        }

        GLES32.glDeleteShader(vertexShader)
        GLES32.glDeleteShader(fragmentShader)

        // 1x1 dummy 2D texture so unit 1 always holds a valid sampler2D alongside OES on unit 0
        val dummyIds = IntArray(1)
        GLES32.glGenTextures(1, dummyIds, 0)
        dummyLutTexId = dummyIds[0]
        GLES32.glBindTexture(GLES32.GL_TEXTURE_2D, dummyLutTexId)
        GLES32.glTexParameteri(GLES32.GL_TEXTURE_2D, GLES32.GL_TEXTURE_MIN_FILTER, GLES32.GL_NEAREST)
        GLES32.glTexParameteri(GLES32.GL_TEXTURE_2D, GLES32.GL_TEXTURE_MAG_FILTER, GLES32.GL_NEAREST)
        val px = ByteBuffer.allocateDirect(4).apply {
            put(byteArrayOf(0, 0, 0, -1))
            position(0)
        }
        GLES32.glTexImage2D(GLES32.GL_TEXTURE_2D, 0, GLES30.GL_RGBA8, 1, 1, 0, GLES32.GL_RGBA, GLES32.GL_UNSIGNED_BYTE, px)
        GLES32.glBindTexture(GLES32.GL_TEXTURE_2D, 0)

        posHandle = GLES32.glGetAttribLocation(programId, "aPosition")
        texHandle = GLES32.glGetAttribLocation(programId, "aTexCoord")
        stMatrixHandle = GLES32.glGetUniformLocation(programId, "uStMatrix")
        scaleHandle = GLES32.glGetUniformLocation(programId, "uScale")
        flipHandle = GLES32.glGetUniformLocation(programId, "uFlip")
        displayRotHandle = GLES32.glGetUniformLocation(programId, "uDisplayRot")
        enableGradingHandle = GLES32.glGetUniformLocation(programId, "uEnableGrading")
        brightnessHandle = GLES32.glGetUniformLocation(programId, "uBrightness")
        distortionHandle = GLES32.glGetUniformLocation(programId, "uDistortionK")
        texelSizeHandle = GLES32.glGetUniformLocation(programId, "uTexelSize")
        contrastHandle = GLES32.glGetUniformLocation(programId, "uContrast")
        saturationHandle = GLES32.glGetUniformLocation(programId, "uSaturation")
        warmthHandle = GLES32.glGetUniformLocation(programId, "uWarmth")
        shadowLiftHandle = GLES32.glGetUniformLocation(programId, "uShadowLift")
        highlightRollHandle = GLES32.glGetUniformLocation(programId, "uHighlightRoll")
        shadowTintHandle = GLES32.glGetUniformLocation(programId, "uShadowTint")
        highlightTintHandle = GLES32.glGetUniformLocation(programId, "uHighlightTint")
        vignetteHandle = GLES32.glGetUniformLocation(programId, "uVignette")
        assistFlagsHandle = GLES32.glGetUniformLocation(programId, "uAssistFlags")
        zebraThresholdHandle = GLES32.glGetUniformLocation(programId, "uZebraThreshold")
        peakingColorHandle = GLES32.glGetUniformLocation(programId, "uPeakingColor")
        hasLutHandle = GLES32.glGetUniformLocation(programId, "uHasLut")
        lutSizeHandle = GLES32.glGetUniformLocation(programId, "uLutSize")
        lutTexUniformHandle = GLES32.glGetUniformLocation(programId, "uLutTexture")
        textureUniformHandle = GLES32.glGetUniformLocation(programId, "uTexture")

        checkGlError("shader.init")
    }

    fun draw(
        oesTextureId: Int,
        lutTextureId: Int,
        lutSize: Int,
        stMatrix: FloatArray,
        scaleX: Float,
        scaleY: Float,
        flipX: Float = 1f,
        flipY: Float = 1f,
        displayRotationDegrees: Int = 0,
        enableGrading: Boolean = true,
        brightness: Float,
        distortionK: Float,
        texelX: Float,
        texelY: Float,
        grade: ColorGradeParams,
        assistFlags: Int,
        zebraThreshold: Float,
        peakingR: Float,
        peakingG: Float,
        peakingB: Float
    ) {
        if (programId == 0) return

        GLES32.glUseProgram(programId)

        GLES32.glActiveTexture(GLES32.GL_TEXTURE0)
        GLES32.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTextureId)
        GLES32.glUniform1i(textureUniformHandle, 0)

        val useLut = enableGrading && lutTextureId != 0 && lutSize >= 2
        GLES32.glActiveTexture(GLES32.GL_TEXTURE1)
        GLES32.glBindTexture(GLES32.GL_TEXTURE_2D, if (useLut) lutTextureId else dummyLutTexId)
        GLES32.glUniform1i(lutTexUniformHandle, 1)
        GLES32.glUniform1f(hasLutHandle, if (useLut) 1f else 0f)
        GLES32.glUniform1f(lutSizeHandle, if (useLut) lutSize.toFloat() else 33f)

        GLES32.glUniformMatrix4fv(stMatrixHandle, 1, false, stMatrix, 0)
        GLES32.glUniform2f(scaleHandle, scaleX, scaleY)
        GLES32.glUniform2f(flipHandle, flipX, flipY)
        val rotQuadrants = (((displayRotationDegrees % 360) + 360) % 360) / 90
        GLES32.glUniform1i(displayRotHandle, rotQuadrants)
        GLES32.glUniform1f(enableGradingHandle, if (enableGrading) 1f else 0f)
        GLES32.glUniform1f(brightnessHandle, brightness)
        GLES32.glUniform1f(distortionHandle, distortionK)
        GLES32.glUniform2f(texelSizeHandle, texelX, texelY)

        GLES32.glUniform1f(contrastHandle, grade.contrast)
        GLES32.glUniform1f(saturationHandle, grade.saturation)
        GLES32.glUniform1f(warmthHandle, grade.warmth)
        GLES32.glUniform1f(shadowLiftHandle, grade.shadowLift)
        GLES32.glUniform1f(highlightRollHandle, grade.highlightRoll)
        GLES32.glUniform3f(shadowTintHandle, grade.shadowR, grade.shadowG, grade.shadowB)
        GLES32.glUniform3f(highlightTintHandle, grade.highR, grade.highG, grade.highB)
        GLES32.glUniform1f(vignetteHandle, grade.vignette)

        GLES32.glUniform1i(assistFlagsHandle, assistFlags)
        GLES32.glUniform1f(zebraThresholdHandle, zebraThreshold)
        GLES32.glUniform3f(peakingColorHandle, peakingR, peakingG, peakingB)

        GLES32.glEnableVertexAttribArray(posHandle)
        GLES32.glVertexAttribPointer(posHandle, 2, GLES32.GL_FLOAT, false, 0, vertexBuffer)

        GLES32.glEnableVertexAttribArray(texHandle)
        GLES32.glVertexAttribPointer(texHandle, 2, GLES32.GL_FLOAT, false, 0, texCoordBuffer)

        GLES32.glDrawArrays(GLES32.GL_TRIANGLE_STRIP, 0, 4)

        GLES32.glDisableVertexAttribArray(posHandle)
        GLES32.glDisableVertexAttribArray(texHandle)
        GLES32.glActiveTexture(GLES32.GL_TEXTURE1)
        GLES32.glBindTexture(GLES32.GL_TEXTURE_2D, 0)
        GLES32.glActiveTexture(GLES32.GL_TEXTURE0)
        GLES32.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, 0)
    }

    fun release() {
        if (programId != 0) {
            GLES32.glDeleteProgram(programId)
            programId = 0
        }
        if (dummyLutTexId != 0) {
            GLES32.glDeleteTextures(1, intArrayOf(dummyLutTexId), 0)
            dummyLutTexId = 0
        }
    }

    private fun compileShader(type: Int, source: String): Int {
        val shader = GLES32.glCreateShader(type)
        GLES32.glShaderSource(shader, source)
        GLES32.glCompileShader(shader)
        val status = IntArray(1)
        GLES32.glGetShaderiv(shader, GLES32.GL_COMPILE_STATUS, status, 0)
        if (status[0] == 0) {
            val err = GLES32.glGetShaderInfoLog(shader)
            GLES32.glDeleteShader(shader)
            throw RuntimeException("Shader compile failed: $err")
        }
        return shader
    }

    private fun createFloatBuffer(data: FloatArray): FloatBuffer =
        ByteBuffer.allocateDirect(data.size * 4)
            .order(ByteOrder.nativeOrder())
            .asFloatBuffer()
            .apply {
                put(data)
                position(0)
            }

    companion object {
        private const val TAG = "CineGL"

        const val ASSIST_PEAKING = 1
        const val ASSIST_ZEBRAS = 2
        const val ASSIST_FALSE_COLOR = 4

        fun checkGlError(op: String): Int {
            var lastErr = GLES32.GL_NO_ERROR
            while (true) {
                val err = GLES32.glGetError()
                if (err == GLES32.GL_NO_ERROR) break
                lastErr = err
                Log.e(TAG, "GL error at $op: 0x${Integer.toHexString(err)}")
            }
            return lastErr
        }

        private const val VERTEX_SHADER = """
            #version 300 es
            in vec2 aPosition;
            in vec2 aTexCoord;
            uniform vec2 uScale;
            uniform vec2 uFlip;
            uniform int uDisplayRot;
            out vec2 vRawUv;
            void main() {
                gl_Position = vec4(aPosition * uScale * uFlip, 0.0, 1.0);
                vec2 uv = aTexCoord;
                if (uDisplayRot == 1) {
                    vRawUv = vec2(uv.y, 1.0 - uv.x);
                } else if (uDisplayRot == 2) {
                    vRawUv = vec2(1.0 - uv.x, 1.0 - uv.y);
                } else if (uDisplayRot == 3) {
                    vRawUv = vec2(1.0 - uv.y, uv.x);
                } else {
                    vRawUv = uv;
                }
            }
        """

        private const val FRAGMENT_SHADER = """
            #version 300 es
            #extension GL_OES_EGL_image_external_essl3 : require
            precision highp float;
            precision highp int;

            uniform samplerExternalOES uTexture;
            uniform highp sampler2D uLutTexture;
            uniform float uHasLut;
            uniform float uLutSize;

            uniform mat4 uStMatrix;
            uniform int uDisplayRot;
            uniform float uEnableGrading;
            uniform float uBrightness;
            uniform float uDistortionK;
            uniform vec2 uTexelSize;

            uniform float uContrast;
            uniform float uSaturation;
            uniform float uWarmth;
            uniform float uShadowLift;
            uniform float uHighlightRoll;
            uniform vec3 uShadowTint;
            uniform vec3 uHighlightTint;
            uniform float uVignette;

            uniform int uAssistFlags;
            uniform float uZebraThreshold;
            uniform vec3 uPeakingColor;

            in vec2 vRawUv;
            out vec4 fragColor;

            float getLuma(vec3 rgb) {
                return dot(rgb, vec3(0.299, 0.587, 0.114));
            }

            vec2 displayOffsetToPortraitUv(vec2 duv) {
                if (uDisplayRot == 1) return vec2(duv.y, -duv.x);
                if (uDisplayRot == 2) return vec2(-duv.x, -duv.y);
                if (uDisplayRot == 3) return vec2(-duv.y, duv.x);
                return duv;
            }

            vec3 sampleCubeLut(vec3 rgb) {
                float n = uLutSize;
                float nMinus1 = n - 1.0;
                float blueScaled = clamp(rgb.b, 0.0, 1.0) * nMinus1;
                float slice0 = floor(blueScaled);
                float slice1 = min(slice0 + 1.0, nMinus1);
                float frac = blueScaled - slice0;

                float rCoord = clamp(rgb.r, 0.0, 1.0) * nMinus1 + 0.5;
                float vCoord = (clamp(rgb.g, 0.0, 1.0) * nMinus1 + 0.5) / n;
                float invStripW = 1.0 / (n * n);

                vec3 c0 = texture(uLutTexture, vec2((slice0 * n + rCoord) * invStripW, vCoord)).rgb;
                vec3 c1 = texture(uLutTexture, vec2((slice1 * n + rCoord) * invStripW, vCoord)).rgb;
                return mix(c0, c1, frac);
            }

            void main() {
                vec2 uv = vRawUv;
                if (uEnableGrading > 0.5 && abs(uDistortionK) > 0.001) {
                    vec2 d = uv - vec2(0.5);
                    uv = vec2(0.5) + d * (1.0 + uDistortionK * dot(d, d));
                }

                vec2 tc = (uStMatrix * vec4(uv, 0.0, 1.0)).xy;
                vec3 rawColor = texture(uTexture, tc).rgb;

                if (uEnableGrading < 0.5) {
                    fragColor = vec4(rawColor, 1.0);
                    return;
                }

                vec3 c = rawColor;
                c.r *= (1.0 + uWarmth * 0.45);
                c.b *= (1.0 - uWarmth * 0.45);
                c = clamp((c - 0.5) * uContrast + 0.5 + uShadowLift * (1.0 - c), 0.0, 1.0);
                if (uHighlightRoll > 0.001) {
                    c = c - uHighlightRoll * c * c * max(c - 0.5, 0.0);
                }
                float luma = getLuma(c);
                c = mix(vec3(luma), c, uSaturation);
                float shW = (1.0 - luma) * (1.0 - luma);
                float hiW = luma * luma;
                c = clamp(c + uShadowTint * shW + uHighlightTint * hiW, 0.0, 1.0);

                if (uHasLut > 0.5) {
                    c = sampleCubeLut(c);
                }

                if (uVignette > 0.001) {
                    vec2 vd = vRawUv - vec2(0.5);
                    float vf = clamp(1.0 - dot(vd, vd) * uVignette * 2.1, 0.45, 1.0);
                    c *= vf;
                }
                c = clamp(c, 0.0, 1.0);

                if ((uAssistFlags & 4) != 0) {
                    float rawY = getLuma(rawColor);
                    if (rawY < 0.06) c = vec3(0.48, 0.0, 0.78);
                    else if (rawY < 0.18) c = vec3(0.06, 0.30, 0.90);
                    else if (rawY < 0.36) c = vec3(0.0, 0.65, 0.66);
                    else if (rawY < 0.50) c = vec3(0.14, 0.78, 0.24);
                    else if (rawY < 0.66) c = vec3(0.96, 0.48, 0.68);
                    else if (rawY < 0.88) c = vec3(0.96, 0.84, 0.12);
                    else c = vec3(0.96, 0.12, 0.12);
                }
                if ((uAssistFlags & 2) != 0) {
                    float rawY = getLuma(rawColor);
                    if (rawY >= uZebraThreshold) {
                        float stripe = mod(floor((gl_FragCoord.x + gl_FragCoord.y) * 0.22), 2.0);
                        c = mix(c, vec3(stripe), 0.78);
                    }
                }
                if ((uAssistFlags & 1) != 0) {
                    vec2 offN = displayOffsetToPortraitUv(vec2(0.0, uTexelSize.y));
                    vec2 offE = displayOffsetToPortraitUv(vec2(uTexelSize.x, 0.0));
                    vec2 tcN = (uStMatrix * vec4(uv + offN, 0.0, 1.0)).xy;
                    vec2 tcS = (uStMatrix * vec4(uv - offN, 0.0, 1.0)).xy;
                    vec2 tcE = (uStMatrix * vec4(uv + offE, 0.0, 1.0)).xy;
                    vec2 tcW = (uStMatrix * vec4(uv - offE, 0.0, 1.0)).xy;
                    float yN = getLuma(texture(uTexture, tcN).rgb);
                    float yS = getLuma(texture(uTexture, tcS).rgb);
                    float yE = getLuma(texture(uTexture, tcE).rgb);
                    float yW = getLuma(texture(uTexture, tcW).rgb);
                    float edge = abs(yN - yS) + abs(yE - yW);
                    if (edge > 0.13) {
                        c = mix(c, uPeakingColor, clamp((edge - 0.13) * 5.2, 0.0, 0.95));
                    }
                }

                fragColor = vec4(c * uBrightness, 1.0);
            }
        """
    }
}

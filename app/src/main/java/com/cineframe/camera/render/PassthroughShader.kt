package com.cineframe.camera.render

import android.opengl.GLES11Ext
import android.opengl.GLES20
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
    private var assistModeHandle: Int = 0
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
        val vertexShader = compileShader(GLES20.GL_VERTEX_SHADER, VERTEX_SHADER)
        val fragmentShader = compileShader(GLES20.GL_FRAGMENT_SHADER, FRAGMENT_SHADER)

        programId = GLES20.glCreateProgram().also { prog ->
            GLES20.glAttachShader(prog, vertexShader)
            GLES20.glAttachShader(prog, fragmentShader)
            GLES20.glLinkProgram(prog)
            val linkStatus = IntArray(1)
            GLES20.glGetProgramiv(prog, GLES20.GL_LINK_STATUS, linkStatus, 0)
            if (linkStatus[0] == 0) {
                val err = GLES20.glGetProgramInfoLog(prog)
                GLES20.glDeleteProgram(prog)
                throw RuntimeException("Shader link failed: $err")
            }
        }

        GLES20.glDeleteShader(vertexShader)
        GLES20.glDeleteShader(fragmentShader)

        // 1x1 dummy 2D texture so unit 1 always holds a valid sampler2D (prevents GL_INVALID_OPERATION with OES on unit 0)
        val dummyIds = IntArray(1)
        GLES20.glGenTextures(1, dummyIds, 0)
        dummyLutTexId = dummyIds[0]
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, dummyLutTexId)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_NEAREST)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_NEAREST)
        val px = ByteBuffer.allocateDirect(4).apply {
            put(byteArrayOf(0, 0, 0, -1))
            position(0)
        }
        GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, 1, 1, 0, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, px)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0)

        posHandle = GLES20.glGetAttribLocation(programId, "aPosition")
        texHandle = GLES20.glGetAttribLocation(programId, "aTexCoord")
        stMatrixHandle = GLES20.glGetUniformLocation(programId, "uStMatrix")
        scaleHandle = GLES20.glGetUniformLocation(programId, "uScale")
        brightnessHandle = GLES20.glGetUniformLocation(programId, "uBrightness")
        distortionHandle = GLES20.glGetUniformLocation(programId, "uDistortionK")
        texelSizeHandle = GLES20.glGetUniformLocation(programId, "uTexelSize")
        contrastHandle = GLES20.glGetUniformLocation(programId, "uContrast")
        saturationHandle = GLES20.glGetUniformLocation(programId, "uSaturation")
        warmthHandle = GLES20.glGetUniformLocation(programId, "uWarmth")
        shadowLiftHandle = GLES20.glGetUniformLocation(programId, "uShadowLift")
        highlightRollHandle = GLES20.glGetUniformLocation(programId, "uHighlightRoll")
        shadowTintHandle = GLES20.glGetUniformLocation(programId, "uShadowTint")
        highlightTintHandle = GLES20.glGetUniformLocation(programId, "uHighlightTint")
        vignetteHandle = GLES20.glGetUniformLocation(programId, "uVignette")
        assistModeHandle = GLES20.glGetUniformLocation(programId, "uAssistMode")
        zebraThresholdHandle = GLES20.glGetUniformLocation(programId, "uZebraThreshold")
        peakingColorHandle = GLES20.glGetUniformLocation(programId, "uPeakingColor")
        hasLutHandle = GLES20.glGetUniformLocation(programId, "uHasLut")
        lutSizeHandle = GLES20.glGetUniformLocation(programId, "uLutSize")
        lutTexUniformHandle = GLES20.glGetUniformLocation(programId, "uLutTexture")
        textureUniformHandle = GLES20.glGetUniformLocation(programId, "uTexture")
    }

    fun draw(
        oesTextureId: Int,
        lutTextureId: Int,
        lutSize: Int,
        stMatrix: FloatArray,
        scaleX: Float,
        scaleY: Float,
        brightness: Float,
        distortionK: Float,
        texelX: Float,
        texelY: Float,
        grade: ColorGradeParams,
        assistMode: AssistOverlayMode,
        zebraThreshold: Float,
        peakingR: Float,
        peakingG: Float,
        peakingB: Float
    ) {
        if (programId == 0) return

        GLES20.glUseProgram(programId)

        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTextureId)
        GLES20.glUniform1i(textureUniformHandle, 0)

        val useLut = lutTextureId != 0 && lutSize >= 2
        GLES20.glActiveTexture(GLES20.GL_TEXTURE1)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, if (useLut) lutTextureId else dummyLutTexId)
        GLES20.glUniform1i(lutTexUniformHandle, 1)
        GLES20.glUniform1f(hasLutHandle, if (useLut) 1f else 0f)
        GLES20.glUniform1f(lutSizeHandle, if (useLut) lutSize.toFloat() else 33f)

        GLES20.glUniformMatrix4fv(stMatrixHandle, 1, false, stMatrix, 0)
        GLES20.glUniform2f(scaleHandle, scaleX, scaleY)
        GLES20.glUniform1f(brightnessHandle, brightness)
        GLES20.glUniform1f(distortionHandle, distortionK)
        GLES20.glUniform2f(texelSizeHandle, texelX, texelY)

        GLES20.glUniform1f(contrastHandle, grade.contrast)
        GLES20.glUniform1f(saturationHandle, grade.saturation)
        GLES20.glUniform1f(warmthHandle, grade.warmth)
        GLES20.glUniform1f(shadowLiftHandle, grade.shadowLift)
        GLES20.glUniform1f(highlightRollHandle, grade.highlightRoll)
        GLES20.glUniform3f(shadowTintHandle, grade.shadowR, grade.shadowG, grade.shadowB)
        GLES20.glUniform3f(highlightTintHandle, grade.highR, grade.highG, grade.highB)
        GLES20.glUniform1f(vignetteHandle, grade.vignette)

        GLES20.glUniform1f(assistModeHandle, assistMode.code.toFloat())
        GLES20.glUniform1f(zebraThresholdHandle, zebraThreshold)
        GLES20.glUniform3f(peakingColorHandle, peakingR, peakingG, peakingB)

        GLES20.glEnableVertexAttribArray(posHandle)
        GLES20.glVertexAttribPointer(posHandle, 2, GLES20.GL_FLOAT, false, 0, vertexBuffer)

        GLES20.glEnableVertexAttribArray(texHandle)
        GLES20.glVertexAttribPointer(texHandle, 2, GLES20.GL_FLOAT, false, 0, texCoordBuffer)

        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)

        GLES20.glDisableVertexAttribArray(posHandle)
        GLES20.glDisableVertexAttribArray(texHandle)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE1)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, 0)
    }

    fun release() {
        if (programId != 0) {
            GLES20.glDeleteProgram(programId)
            programId = 0
        }
        if (dummyLutTexId != 0) {
            GLES20.glDeleteTextures(1, intArrayOf(dummyLutTexId), 0)
            dummyLutTexId = 0
        }
    }

    private fun compileShader(type: Int, source: String): Int {
        val shader = GLES20.glCreateShader(type)
        GLES20.glShaderSource(shader, source)
        GLES20.glCompileShader(shader)
        val status = IntArray(1)
        GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, status, 0)
        if (status[0] == 0) {
            val err = GLES20.glGetShaderInfoLog(shader)
            GLES20.glDeleteShader(shader)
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
        private const val VERTEX_SHADER = """
            attribute vec2 aPosition;
            attribute vec2 aTexCoord;
            uniform vec2 uScale;
            varying vec2 vRawUv;
            void main() {
                gl_Position = vec4(aPosition * uScale, 0.0, 1.0);
                vRawUv = aTexCoord;
            }
        """

        private const val FRAGMENT_SHADER = """
            #extension GL_OES_EGL_image_external : require
            #ifdef GL_FRAGMENT_PRECISION_HIGH
            precision highp float;
            #else
            precision mediump float;
            #endif

            uniform samplerExternalOES uTexture;
            uniform sampler2D uLutTexture;
            uniform float uHasLut;
            uniform float uLutSize;

            uniform mat4 uStMatrix;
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

            uniform float uAssistMode;
            uniform float uZebraThreshold;
            uniform vec3 uPeakingColor;

            varying vec2 vRawUv;

            float getLuma(vec3 rgb) {
                return dot(rgb, vec3(0.299, 0.587, 0.114));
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

                vec3 c0 = texture2D(uLutTexture, vec2((slice0 * n + rCoord) * invStripW, vCoord)).rgb;
                vec3 c1 = texture2D(uLutTexture, vec2((slice1 * n + rCoord) * invStripW, vCoord)).rgb;
                return mix(c0, c1, frac);
            }

            void main() {
                vec2 uv = vRawUv;
                if (abs(uDistortionK) > 0.001) {
                    vec2 d = uv - vec2(0.5);
                    uv = vec2(0.5) + d * (1.0 + uDistortionK * dot(d, d));
                }

                vec2 tc = (uStMatrix * vec4(uv, 0.0, 1.0)).xy;
                vec3 rawColor = texture2D(uTexture, tc).rgb;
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

                if (uAssistMode > 0.5 && uAssistMode < 1.5) {
                    float yN = getLuma(texture2D(uTexture, tc + vec2(0.0, uTexelSize.y)).rgb);
                    float yS = getLuma(texture2D(uTexture, tc - vec2(0.0, uTexelSize.y)).rgb);
                    float yE = getLuma(texture2D(uTexture, tc + vec2(uTexelSize.x, 0.0)).rgb);
                    float yW = getLuma(texture2D(uTexture, tc - vec2(uTexelSize.x, 0.0)).rgb);
                    float edge = abs(yN - yS) + abs(yE - yW);
                    if (edge > 0.13) {
                        c = mix(c, uPeakingColor, clamp((edge - 0.13) * 5.2, 0.0, 0.95));
                    }
                } else if (uAssistMode > 1.5 && uAssistMode < 2.5) {
                    float rawY = getLuma(rawColor);
                    if (rawY >= uZebraThreshold) {
                        float stripe = mod(floor((gl_FragCoord.x + gl_FragCoord.y) * 0.22), 2.0);
                        c = mix(c, vec3(stripe), 0.78);
                    }
                } else if (uAssistMode > 2.5) {
                    float rawY = getLuma(rawColor);
                    if (rawY < 0.06) c = vec3(0.48, 0.0, 0.78);
                    else if (rawY < 0.18) c = vec3(0.06, 0.30, 0.90);
                    else if (rawY < 0.36) c = vec3(0.0, 0.65, 0.66);
                    else if (rawY < 0.50) c = vec3(0.14, 0.78, 0.24);
                    else if (rawY < 0.66) c = vec3(0.96, 0.48, 0.68);
                    else if (rawY < 0.88) c = vec3(0.96, 0.84, 0.12);
                    else c = vec3(0.96, 0.12, 0.12);
                }

                gl_FragColor = vec4(c * uBrightness, 1.0);
            }
        """
    }
}

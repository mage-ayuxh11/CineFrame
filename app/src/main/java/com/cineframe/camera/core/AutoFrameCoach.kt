package com.cineframe.camera.core

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.hypot
import kotlin.math.roundToInt

enum class CoachMode(val label: String) {
    OFF("COACH"),
    GUIDE("GUIDE"),
    AUTO("AUTO")
}

data class FramingTelemetry(
    val rollErrorDeg: Float = 0f,      // -45..+45 deg from nearest horizontal/vertical
    val flatOffsetX: Float = 0f,       // -1..+1 normalized offset for overhead flat-lay shots
    val flatOffsetY: Float = 0f,
    val isFlatLay: Boolean = false,
    val isLevel: Boolean = false,
    val isSteady: Boolean = false,
    val hint: String = ""
)

class AutoFrameCoach(
    context: Context,
    private val onUpdate: (FramingTelemetry) -> Unit
) : SensorEventListener {

    private val sensorManager = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    private val accelSensor: Sensor? =
        sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)

    private var fx = 0f
    private var fy = 9.81f
    private var fz = 0f
    private var prevAx = 0f
    private var prevAy = 9.81f
    private var prevAz = 0f
    private var smoothShake = 0f
    private var initialized = false
    private var lastEmitNs = 0L

    fun start() {
        val sensor = accelSensor ?: return
        initialized = false
        smoothShake = 0f
        sensorManager.registerListener(this, sensor, SensorManager.SENSOR_DELAY_UI)
    }

    fun stop() {
        sensorManager.unregisterListener(this)
    }

    override fun onSensorChanged(event: SensorEvent) {
        if (event.sensor.type != Sensor.TYPE_ACCELEROMETER) return
        val ax = event.values[0]
        val ay = event.values[1]
        val az = event.values[2]

        if (!initialized) {
            fx = ax; fy = ay; fz = az
            prevAx = ax; prevAy = ay; prevAz = az
            initialized = true
        } else {
            val alpha = 0.20f
            fx += alpha * (ax - fx)
            fy += alpha * (ay - fy)
            fz += alpha * (az - fz)

            val instantShake = abs(ax - prevAx) + abs(ay - prevAy) + abs(az - prevAz)
            smoothShake += 0.25f * (instantShake - smoothShake)
            prevAx = ax; prevAy = ay; prevAz = az
        }

        // Throttle UI updates to ~30fps so Compose stays silky smooth
        val now = event.timestamp
        if (now - lastEmitNs < 32_000_000L) return
        lastEmitNs = now

        val isFlatLay = abs(fz) > 8.2f
        val isSteady = smoothShake < 0.42f

        if (isFlatLay) {
            val offX = (fx / 4.5f).coerceIn(-1f, 1f)
            val offY = (fy / 4.5f).coerceIn(-1f, 1f)
            val isLevel = hypot(fx.toDouble(), fy.toDouble()) < 0.75
            val hint = when {
                !isLevel -> "CENTER BUBBLE"
                !isSteady -> "HOLD STEADY"
                else -> "FLAT • READY"
            }
            onUpdate(
                FramingTelemetry(
                    rollErrorDeg = 0f,
                    flatOffsetX = offX,
                    flatOffsetY = offY,
                    isFlatLay = true,
                    isLevel = isLevel,
                    isSteady = isSteady,
                    hint = hint
                )
            )
        } else {
            val rawDeg = Math.toDegrees(atan2(fx.toDouble(), fy.toDouble())).toFloat()
            val nearest90 = (rawDeg / 90f).roundToInt() * 90f
            val errDeg = (rawDeg - nearest90).coerceIn(-45f, 45f)
            val isLevel = abs(errDeg) <= 1.8f
            val hint = when {
                errDeg > 1.8f -> "TILT LEFT"
                errDeg < -1.8f -> "TILT RIGHT"
                !isSteady -> "HOLD STEADY"
                else -> "LEVEL • READY"
            }
            onUpdate(
                FramingTelemetry(
                    rollErrorDeg = errDeg,
                    isFlatLay = false,
                    isLevel = isLevel,
                    isSteady = isSteady,
                    hint = hint
                )
            )
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
}

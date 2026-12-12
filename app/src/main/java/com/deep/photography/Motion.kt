package com.deep.photography

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.delay
import kotlin.math.atan2
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Spirit level + shake detector.
 * roll: how far the phone is rotated clockwise (degrees, -180..180, 0 = upright portrait).
 * deviation: tilt away from the nearest straight orientation (portrait or landscape) — this is the horizon error.
 */
class Motion(context: Context) : SensorEventListener {
    private val sm = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager

    var roll by mutableFloatStateOf(0f)
        private set
    var deviation by mutableFloatStateOf(0f)
        private set
    var pitch by mutableFloatStateOf(0f)
        private set

    @Volatile
    var shake = 0f
        private set

    private var gx = 0f
    private var gy = 9.8f
    private var gz = 0f
    private val hasGyro = sm.getDefaultSensor(Sensor.TYPE_GYROSCOPE) != null

    fun start() {
        val g = sm.getDefaultSensor(Sensor.TYPE_GRAVITY) ?: sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
        g?.let { sm.registerListener(this, it, SensorManager.SENSOR_DELAY_GAME) }
        sm.getDefaultSensor(Sensor.TYPE_GYROSCOPE)?.let { sm.registerListener(this, it, SensorManager.SENSOR_DELAY_GAME) }
    }

    fun stop() = sm.unregisterListener(this)

    override fun onSensorChanged(e: SensorEvent) {
        if (e.sensor.type == Sensor.TYPE_GYROSCOPE) {
            val x = e.values[0]
            val y = e.values[1]
            val z = e.values[2]
            shake = sqrt(x * x + y * y + z * z)
            return
        }
        val a = 0.2f
        gx += a * (e.values[0] - gx)
        gy += a * (e.values[1] - gy)
        gz += a * (e.values[2] - gz)
        val r = Math.toDegrees(atan2(-gx.toDouble(), gy.toDouble())).toFloat()
        roll = r
        deviation = r - (r / 90f).roundToInt() * 90f
        pitch = Math.toDegrees(atan2(gz.toDouble(), sqrt((gx * gx + gy * gy).toDouble()))).toFloat()
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}

    /** Waits until the phone has been still for ~250 ms (or the timeout passes). */
    suspend fun waitSteady(timeoutMs: Long): Boolean {
        if (!hasGyro) {
            delay(300)
            return true
        }
        val start = System.currentTimeMillis()
        var calmSince = -1L
        while (System.currentTimeMillis() - start < timeoutMs) {
            val now = System.currentTimeMillis()
            if (shake < 0.06f) {
                if (calmSince < 0) calmSince = now
                if (now - calmSince > 250) return true
            } else {
                calmSince = -1
            }
            delay(20)
        }
        return false
    }
}

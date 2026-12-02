package com.example.orm

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.SystemClock
import kotlin.math.sqrt

/**
 * Tracks recent hand rotational/translational motion via gyroscope (or linear
 * acceleration fallback) so auto-capture can favor steady moments between shakes.
 */
class HandMotionMonitor(context: Context) : SensorEventListener {
    private val sensorManager = context.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
    private val gyro = sensorManager?.getDefaultSensor(Sensor.TYPE_GYROSCOPE)
    private val linearAccel = if (gyro == null) sensorManager?.getDefaultSensor(Sensor.TYPE_LINEAR_ACCELERATION) else null
    private val activeSensor = gyro ?: linearAccel
    private val isGyro = gyro != null

    private var registered = false
    private var smoothed = 0f
    private var recentPeak = 0f
    private var lastPeakNs = 0L

    val available: Boolean get() = activeSensor != null

    @Synchronized
    fun start() {
        if (registered || activeSensor == null) return
        smoothed = 0f
        recentPeak = 0f
        lastPeakNs = SystemClock.elapsedRealtimeNanos()
        registered = sensorManager?.registerListener(this, activeSensor, SensorManager.SENSOR_DELAY_GAME) == true
    }

    @Synchronized
    fun stop() {
        if (!registered) return
        sensorManager?.unregisterListener(this)
        registered = false
        smoothed = 0f
        recentPeak = 0f
    }

    /** Returns recent peak angular-equivalent motion in rad/s (0f when sensor unavailable). */
    @Synchronized
    fun currentMotion(): Float {
        if (!registered) return 0f
        val now = SystemClock.elapsedRealtimeNanos()
        val ageMs = (now - lastPeakNs) / 1_000_000f
        if (ageMs > 180f) {
            recentPeak = smoothed
            lastPeakNs = now
        }
        return maxOf(smoothed, recentPeak * 0.85f)
    }

    @Synchronized
    override fun onSensorChanged(event: SensorEvent) {
        val raw = sqrt(
            event.values[0] * event.values[0] +
                event.values[1] * event.values[1] +
                event.values[2] * event.values[2]
        )
        // Scale linear acceleration (m/s^2) roughly to rad/s equivalent for the shared threshold.
        val magnitude = if (isGyro) raw else raw * 0.4f
        smoothed = smoothed * 0.65f + magnitude * 0.35f
        val now = SystemClock.elapsedRealtimeNanos()
        if (magnitude >= recentPeak || now - lastPeakNs > 160_000_000L) {
            recentPeak = magnitude
            lastPeakNs = now
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
}

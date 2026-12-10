package com.ultracamera.pro.sensors

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import kotlin.math.atan2
import kotlin.math.sqrt

/**
 * Gyroscope + gravity: electronic level (roll/pitch), tripod detection (very low angular
 * velocity for >1.5 s), and yaw integration for panorama sweeps.
 */
class MotionSensors(context: Context) : SensorEventListener {
    private val sm = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    private val gyro = sm.getDefaultSensor(Sensor.TYPE_GYROSCOPE)
    private val gravity = sm.getDefaultSensor(Sensor.TYPE_GRAVITY) ?: sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)

    @Volatile var rollDeg = 0f; private set
    @Volatile var pitchDeg = 0f; private set
    @Volatile var angularSpeed = 0f; private set
    private var stillSinceNs = 0L
    private var lastGyroNs = 0L

    /** Integrated rotation about the device's X/Y axes (radians) since [resetIntegration]. */
    @Volatile var yawAboutY = 0f; private set
    @Volatile var yawAboutX = 0f; private set

    val hasGyro get() = gyro != null

    var listener: (() -> Unit)? = null

    fun start() {
        gyro?.let { sm.registerListener(this, it, SensorManager.SENSOR_DELAY_GAME) }
        gravity?.let { sm.registerListener(this, it, SensorManager.SENSOR_DELAY_UI) }
    }

    fun stop() = sm.unregisterListener(this)

    fun resetIntegration() { yawAboutY = 0f; yawAboutX = 0f }

    /** True when the device has been essentially motionless (tripod / resting) for 1.5 s. */
    val isStill: Boolean
        get() = gyro != null && stillSinceNs > 0 && System.nanoTime() - stillSinceNs > 1_500_000_000L

    override fun onSensorChanged(e: SensorEvent) {
        when (e.sensor.type) {
            Sensor.TYPE_GYROSCOPE -> {
                val (x, y, z) = Triple(e.values[0], e.values[1], e.values[2])
                val speed = sqrt(x * x + y * y + z * z)
                angularSpeed = speed
                if (speed < 0.012f) { if (stillSinceNs == 0L) stillSinceNs = System.nanoTime() } else stillSinceNs = 0L
                if (lastGyroNs != 0L) {
                    val dt = (e.timestamp - lastGyroNs) / 1e9f
                    if (dt in 0f..0.2f) { yawAboutY += y * dt; yawAboutX += x * dt }
                }
                lastGyroNs = e.timestamp
            }
            else -> {
                val gx = e.values[0]
                val gy = e.values[1]
                val gz = e.values[2]
                // Roll: rotation of the screen plane relative to gravity (portrait upright = 0).
                rollDeg = Math.toDegrees(atan2(gx.toDouble(), gy.toDouble())).toFloat()
                pitchDeg = Math.toDegrees(atan2(gz.toDouble(), sqrt((gx * gx + gy * gy).toDouble()))).toFloat()
                listener?.invoke()
            }
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
}

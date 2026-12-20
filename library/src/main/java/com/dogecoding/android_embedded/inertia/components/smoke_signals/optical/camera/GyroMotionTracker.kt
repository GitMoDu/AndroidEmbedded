package com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.camera

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import kotlin.math.PI
import kotlin.math.atan
import kotlin.math.tan

/**
 * Integrates high-rate gyroscope angular velocity (`Sensor.TYPE_GYROSCOPE`) between camera frames
 * and converts inter-frame device rotation into upright-normalized image shifts `(dxNorm, dyNorm)`
 * and in-plane roll `(dRollRad)`.
 *
 * Used as a 1-frame feed-forward predictor for `OpticalStripTracker` so handheld tremor stays
 * locked even during all-dark (`0x00`) frames when 0 LEDs are visible.
 */
class GyroMotionTracker(context: Context) : SensorEventListener {

    data class FrameMotionDelta(
        val shiftNormX: Float = 0f,
        val shiftNormY: Float = 0f,
        val deltaRollRad: Float = 0f,
    )

    private val sensorManager: SensorManager? =
        context.applicationContext.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
    private val gyroSensor: Sensor? = sensorManager?.getDefaultSensor(Sensor.TYPE_GYROSCOPE)

    private val lock = Any()
    private var lastEventTimestampNs: Long = 0L
    private var accRotX: Float = 0f // pitch (around device +X)
    private var accRotY: Float = 0f // yaw   (around device +Y)
    private var accRotZ: Float = 0f // roll  (around device +Z)

    // Base (1x) sensor FOV in radians along sensor long (width) and short (height) axes.
    @Volatile
    private var baseFovLongRad: Float = (65.0 * PI / 180.0).toFloat()

    @Volatile
    private var baseFovShortRad: Float = (50.0 * PI / 180.0).toFloat()

    @Volatile
    private var activeZoomRatio: Float = 1f

    // Effective zoom-adjusted FOV in radians.
    @Volatile
    private var sensorFovLongRad: Float = baseFovLongRad

    @Volatile
    private var sensorFovShortRad: Float = baseFovShortRad

    @Volatile
    private var isStarted: Boolean = false

    val isHardwareAvailable: Boolean
        get() = gyroSensor != null

    fun setCameraFovRadians(fovLongRad: Float, fovShortRad: Float) {
        if (fovLongRad in 0.3f..2.5f && fovShortRad in 0.3f..2.5f) {
            baseFovLongRad = fovLongRad
            baseFovShortRad = fovShortRad
            updateEffectiveFov()
        }
    }

    /**
     * Scales the effective camera FOV by [zoomRatio] using pinhole projection so handheld tremor
     * feed-forward stays calibrated at 2x/3x/4x integer zoom scales.
     */
    fun setZoomRatio(zoomRatio: Float) {
        val clamped = zoomRatio.coerceAtLeast(1f)
        if (clamped != activeZoomRatio) {
            activeZoomRatio = clamped
            updateEffectiveFov()
        }
    }

    private fun updateEffectiveFov() {
        val z = activeZoomRatio.coerceAtLeast(1f)
        sensorFovLongRad = effectiveFovForZoom(baseFovLongRad, z)
        sensorFovShortRad = effectiveFovForZoom(baseFovShortRad, z)
    }

    fun start() {
        val sm = sensorManager ?: return
        val sensor = gyroSensor ?: return
        if (isStarted) return
        synchronized(lock) {
            lastEventTimestampNs = 0L
            accRotX = 0f
            accRotY = 0f
            accRotZ = 0f
        }
        isStarted = sm.registerListener(this, sensor, SensorManager.SENSOR_DELAY_GAME)
    }

    fun stop() {
        if (!isStarted) return
        sensorManager?.unregisterListener(this)
        isStarted = false
        synchronized(lock) {
            lastEventTimestampNs = 0L
            accRotX = 0f
            accRotY = 0f
            accRotZ = 0f
        }
    }

    /**
     * Atomically consumes accumulated angular rotation since the previous camera frame and maps it
     * to upright-normalized image coordinates given [rotationDegrees] (`0`, `90`, `180`, `270`).
     */
    fun consumeFrameDelta(rotationDegrees: Int): FrameMotionDelta {
        val rx: Float
        val ry: Float
        val rz: Float
        synchronized(lock) {
            rx = accRotX
            ry = accRotY
            rz = accRotZ
            accRotX = 0f
            accRotY = 0f
            accRotZ = 0f
        }

        if (rx == 0f && ry == 0f && rz == 0f) {
            return FrameMotionDelta()
        }

        val normRot = ((rotationDegrees % 360) + 360) % 360
        // Portrait back camera (90°): upright X = sensor short axis, upright Y = sensor long axis.
        // Landscape back camera (0°/180°): upright X = sensor long axis, upright Y = sensor short axis.
        val (dxNorm, dyNorm) = when (normRot) {
            90 -> (ry / sensorFovShortRad) to (rx / sensorFovLongRad)
            270 -> (-ry / sensorFovShortRad) to (-rx / sensorFovLongRad)
            180 -> (rx / sensorFovLongRad) to (-ry / sensorFovShortRad)
            else -> (-rx / sensorFovLongRad) to (ry / sensorFovShortRad)
        }

        return FrameMotionDelta(
            shiftNormX = dxNorm.coerceIn(-MAX_FRAME_SHIFT_NORM, MAX_FRAME_SHIFT_NORM),
            shiftNormY = dyNorm.coerceIn(-MAX_FRAME_SHIFT_NORM, MAX_FRAME_SHIFT_NORM),
            deltaRollRad = rz.coerceIn(-MAX_FRAME_ROLL_RAD, MAX_FRAME_ROLL_RAD),
        )
    }

    override fun onSensorChanged(event: SensorEvent) {
        if (event.sensor.type != Sensor.TYPE_GYROSCOPE) return
        val ts = event.timestamp
        synchronized(lock) {
            if (lastEventTimestampNs != 0L && ts > lastEventTimestampNs) {
                val dtSec = ((ts - lastEventTimestampNs) * 1e-9f).coerceAtMost(0.05f)
                accRotX += event.values[0] * dtSec
                accRotY += event.values[1] * dtSec
                accRotZ += event.values[2] * dtSec
            }
            lastEventTimestampNs = ts
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit

    companion object {
        private const val MAX_FRAME_SHIFT_NORM = 0.12f
        private const val MAX_FRAME_ROLL_RAD = 0.15f

        /**
         * Exact pinhole zoom FOV scaling: `2 * atan(tan(baseFov / 2) / zoomRatio)`.
         */
        internal fun effectiveFovForZoom(baseFovRad: Float, zoomRatio: Float): Float {
            val z = zoomRatio.coerceAtLeast(1f).toDouble()
            return (2.0 * atan(tan(baseFovRad.toDouble() * 0.5) / z)).toFloat()
        }
    }
}

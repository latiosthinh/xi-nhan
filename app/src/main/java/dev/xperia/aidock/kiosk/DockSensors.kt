package dev.xperia.aidock.kiosk

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import kotlin.math.abs

/**
 * Face-down detection from the accelerometer (pure, JVM-testable). Lying
 * face down, gravity pulls along -z (about -9.8 m/s²) with x and y near 0.
 * The phone must stay down for [holdMs] before it counts (a bump while
 * picking it up does not snooze anything); lifting it ends face down at once.
 */
class FaceDownDetector(private val holdMs: Long = 1_500L) {

    var faceDown = false
        private set

    private var downSinceMs = -1L

    /** Feed one reading; returns true when [faceDown] changed. */
    fun onAccel(x: Float, y: Float, z: Float, nowMs: Long): Boolean {
        val lyingDown = z < DOWN_Z && abs(x) < FLAT_XY && abs(y) < FLAT_XY
        if (!faceDown) {
            if (!lyingDown) {
                downSinceMs = -1L
                return false
            }
            if (downSinceMs < 0) downSinceMs = nowMs
            if (nowMs - downSinceMs >= holdMs) {
                faceDown = true
                downSinceMs = -1L
                return true
            }
            return false
        }
        if (z > UP_Z) {
            faceDown = false
            return true
        }
        return false
    }

    companion object {
        const val DOWN_Z = -8.0f
        const val UP_Z = -6.0f
        const val FLAT_XY = 3.0f
    }
}

/**
 * Room-light detection from the light sensor (pure, JVM-testable), with
 * hysteresis so a lamp flicker or a hand passing over the phone does not
 * flip the screen: dark below [darkLux], bright again above [brightLux],
 * and either change must hold for [holdMs].
 */
class RoomLightDetector(
    private val darkLux: Float = 5f,
    private val brightLux: Float = 15f,
    private val holdMs: Long = 3_000L,
) {
    var dark = false
        private set

    private var changeSinceMs = -1L

    /** A change is waiting out [holdMs]; feed the same reading again later. */
    val pending: Boolean get() = changeSinceMs >= 0

    val holdTimeMs: Long get() = holdMs

    /** Feed one reading; returns true when [dark] changed. */
    fun onLux(lux: Float, nowMs: Long): Boolean {
        val wantsChange = if (dark) lux > brightLux else lux < darkLux
        if (!wantsChange) {
            changeSinceMs = -1L
            return false
        }
        if (changeSinceMs < 0) changeSinceMs = nowMs
        if (nowMs - changeSinceMs >= holdMs) {
            dark = !dark
            changeSinceMs = -1L
            return true
        }
        return false
    }
}

/**
 * Light sensor + accelerometer for the dock. [start] registers only the
 * sensors that a setting asks for (at the normal, low-power rate); [stop]
 * unregisters both. Readings arrive on the main thread; [onChange] fires
 * only when [roomDark] or [faceDown] actually changes. The last state is
 * kept across stop/start, so a phone left face down stays snoozed while
 * the screen is off.
 */
class DockSensors(context: Context, private val onChange: () -> Unit) : SensorEventListener {

    private val manager: SensorManager? =
        context.applicationContext.getSystemService(SensorManager::class.java)

    private val light = RoomLightDetector()
    private val tilt = FaceDownDetector()

    private var lightOn = false
    private var tiltOn = false

    private val handler = Handler(Looper.getMainLooper())
    private var lastLux = Float.NaN

    /**
     * The light sensor only reports changes: in a room that goes dark and
     * stays dark, no second reading comes to finish the hold. Re-feed the
     * last reading once the hold has passed.
     */
    private val luxRecheck = Runnable {
        if (lightOn && !lastLux.isNaN() && light.onLux(lastLux, SystemClock.elapsedRealtime())) {
            onChange()
        }
    }

    val roomDark: Boolean get() = lightOn && light.dark
    val faceDown: Boolean get() = tiltOn && tilt.faceDown

    fun start(useLight: Boolean, useFaceDown: Boolean) {
        val sm = manager ?: return
        val before = roomDark to faceDown
        sm.unregisterListener(this)
        handler.removeCallbacks(luxRecheck)
        lightOn = false
        tiltOn = false
        if (useLight) {
            sm.getDefaultSensor(Sensor.TYPE_LIGHT)?.let {
                lightOn = sm.registerListener(this, it, SensorManager.SENSOR_DELAY_NORMAL)
            }
        }
        if (useFaceDown) {
            sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)?.let {
                tiltOn = sm.registerListener(this, it, SensorManager.SENSOR_DELAY_NORMAL)
            }
        }
        if ((roomDark to faceDown) != before) onChange()
    }

    fun stop() {
        // lightOn/tiltOn stay as they were: the last known state still
        // applies while the screen is off. [start] resets them.
        manager?.unregisterListener(this)
        handler.removeCallbacks(luxRecheck)
    }

    override fun onSensorChanged(event: SensorEvent) {
        val now = SystemClock.elapsedRealtime()
        val changed = when (event.sensor.type) {
            Sensor.TYPE_LIGHT -> {
                lastLux = event.values[0]
                val flipped = light.onLux(lastLux, now)
                handler.removeCallbacks(luxRecheck)
                if (light.pending) handler.postDelayed(luxRecheck, light.holdTimeMs + 50L)
                flipped
            }
            Sensor.TYPE_ACCELEROMETER ->
                tilt.onAccel(event.values[0], event.values[1], event.values[2], now)
            else -> false
        }
        if (changed) onChange()
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
}

package dev.xperia.aidock.kiosk

import android.content.Context
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.os.Handler
import android.os.Looper
import android.util.Log

/**
 * Turn-signal timing for the camera-flash blinker ("đèn xi nhan"). Pure, so
 * the pattern is JVM-testable: a car's indicator flashes at about 1.5 Hz.
 */
object TurnSignal {
    const val ON_MS = 330L
    const val OFF_MS = 330L

    /** 12 blinks ~ 7.9 s, about as long as the needs-you banner stays up. */
    const val BLINKS = 12

    /** One alert as (torchOn, holdMs) steps; always ends with the torch off. */
    fun steps(blinks: Int = BLINKS): List<Pair<Boolean, Long>> =
        (0 until blinks.coerceAtLeast(0)).flatMap { listOf(true to ON_MS, false to OFF_MS) }
}

/** The flash hardware. [set] returns false when the torch could not be switched. */
interface Torch {
    fun set(on: Boolean): Boolean
}

/** Delayed callbacks; [HandlerScheduler] on the device, a fake in tests. */
interface Scheduler {
    fun post(delayMs: Long, r: Runnable)
    fun cancel(r: Runnable)
}

class HandlerScheduler(private val handler: Handler = Handler(Looper.getMainLooper())) : Scheduler {
    override fun post(delayMs: Long, r: Runnable) {
        handler.postDelayed(r, delayMs)
    }

    override fun cancel(r: Runnable) {
        handler.removeCallbacks(r)
    }
}

/**
 * Blinks the [torch] in the [TurnSignal] pattern. [start] restarts the
 * pattern; [stop] cancels it and always leaves the torch off. A torch that
 * fails (camera busy, no flash) ends the blink quietly.
 */
class FlashBlinker(private val torch: Torch, private val scheduler: Scheduler) {

    private var steps: List<Pair<Boolean, Long>> = emptyList()
    private var index = 0

    var isBlinking = false
        private set

    private val stepRunnable = Runnable { step() }

    fun start(blinks: Int = TurnSignal.BLINKS) {
        stop()
        steps = TurnSignal.steps(blinks)
        if (steps.isEmpty()) return
        index = 0
        isBlinking = true
        step()
    }

    fun stop() {
        scheduler.cancel(stepRunnable)
        if (isBlinking) torch.set(false)
        isBlinking = false
    }

    private fun step() {
        if (!isBlinking) return
        if (index >= steps.size) {
            stop()
            return
        }
        val (on, holdMs) = steps[index++]
        if (!torch.set(on)) {
            stop()
            return
        }
        scheduler.post(holdMs, stepRunnable)
    }
}

/**
 * The back camera's flash through [CameraManager.setTorchMode] (API 23+, no
 * camera permission needed). The camera lookup is an IPC, so call [warm] off
 * the main thread once; [set] then only switches the torch.
 */
class CameraTorch(context: Context) : Torch {

    private val manager: CameraManager? =
        context.applicationContext.getSystemService(CameraManager::class.java)

    private val cameraId: String? by lazy { findFlashCamera(manager) }

    /** Whether this phone has a flash we can use. */
    val available: Boolean get() = cameraId != null

    fun warm() {
        cameraId
    }

    override fun set(on: Boolean): Boolean {
        val id = cameraId ?: return false
        val cm = manager ?: return false
        return try {
            cm.setTorchMode(id, on)
            true
        } catch (e: Exception) {
            // Camera in use by another app, or the flash is overheated.
            Log.w(TAG, "torch $on failed: ${e.javaClass.simpleName}")
            false
        }
    }

    companion object {
        private const val TAG = "aidock-flash"

        /** Back camera with a flash first, then any camera with a flash. */
        fun findFlashCamera(cm: CameraManager?): String? {
            cm ?: return null
            return try {
                val withFlash = cm.cameraIdList.filter { id ->
                    cm.getCameraCharacteristics(id)
                        .get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
                }
                withFlash.firstOrNull { id ->
                    cm.getCameraCharacteristics(id).get(CameraCharacteristics.LENS_FACING) ==
                        CameraCharacteristics.LENS_FACING_BACK
                } ?: withFlash.firstOrNull()
            } catch (e: Exception) {
                Log.w(TAG, "camera lookup failed: ${e.javaClass.simpleName}")
                null
            }
        }
    }
}

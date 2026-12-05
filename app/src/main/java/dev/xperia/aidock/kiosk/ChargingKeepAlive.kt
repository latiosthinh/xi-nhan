package dev.xperia.aidock.kiosk

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Build
import android.view.WindowManager

/**
 * Keep the screen on while the device is charging (FLAG_KEEP_SCREEN_ON is
 * applied/cleared from ACTION_POWER_CONNECTED / ACTION_POWER_DISCONNECTED plus
 * the current BatteryManager state on attach). Registers a receiver only for
 * system broadcasts; RECEIVER_NOT_EXPORTED on API 33+.
 */
class ChargingKeepAlive(private val activity: Activity) {

    private var receiver: BroadcastReceiver? = null

    fun attach() {
        if (receiver != null) return
        val r = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) = applyState()
        }
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_POWER_CONNECTED)
            addAction(Intent.ACTION_POWER_DISCONNECTED)
        }
        try {
            if (Build.VERSION.SDK_INT >= 33) {
                activity.registerReceiver(r, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                activity.registerReceiver(r, filter)
            }
        } catch (_: Exception) {
            return // no keep-alive rather than a crash
        }
        receiver = r
        applyState()
    }

    fun detach() {
        val r = receiver ?: return
        receiver = null
        runCatching { activity.unregisterReceiver(r) }
        activity.window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    private fun applyState() = applyState(activity.window)

    companion object {
        /**
         * Re-derive FLAG_KEEP_SCREEN_ON from the current charging state —
         * used by this instance and by Theme.pulseScreenOn after its hold
         * window so a charging dock never loses the flag to a notification.
         */
        fun applyState(window: android.view.Window) {
            val charging = runCatching {
                window.context.getSystemService(BatteryManager::class.java)?.isCharging == true
            }.getOrDefault(false)
            if (charging) {
                window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            } else {
                window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            }
        }
    }
}

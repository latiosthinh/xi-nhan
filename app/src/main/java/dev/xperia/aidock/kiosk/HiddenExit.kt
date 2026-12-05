package dev.xperia.aidock.kiosk

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.view.MotionEvent
import android.view.View
import android.widget.FrameLayout
import android.widget.EditText
import android.widget.Toast
import dev.xperia.aidock.R
import dev.xperia.aidock.ui.SettingsActivity

/**
 * Hidden exit: long-press the bottom-right corner for 5 s -> PIN dialog ->
 * success opens SettingsActivity. PIN lives in SharedPreferences
 * "aidock_settings" key `exit_pin` (provisioned by scripts/Install-Dock.ps1,
 * default 1234).
 *
 * A transparent click-through overlay sits on top of the content: it consumes
 * only touches that start inside the corner square and passes everything else
 * through (returns false -> siblings below receive the event). The touch path
 * allocates nothing per event (no Rect, no objects; corner bounds computed
 * from view size + a pre-scaled dp constant).
 */
class HiddenExit(private val activity: Activity) {

    private val handler = Handler(Looper.getMainLooper())
    private val cornerPx =
        (CORNER_DP * activity.resources.displayMetrics.density + 0.5f).toInt()
    private val fire = Runnable { showPin() }
    private var overlay: View? = null
    private var armed = false

    fun attach(host: FrameLayout) {
        if (overlay != null) return
        val v = object : View(activity) {
            override fun onTouchEvent(e: MotionEvent): Boolean = handle(e, this)
        }
        host.addView(
            v,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            ),
        )
        overlay = v
    }

    fun detach() {
        handler.removeCallbacks(fire)
        armed = false
        overlay?.let { (it.parent as? FrameLayout)?.removeView(it) }
        overlay = null
    }

    /** Returns true when this gesture is (still) owned by the overlay. */
    private fun handle(e: MotionEvent, v: View): Boolean {
        val left = v.width - cornerPx
        val top = v.height - cornerPx
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                if (e.x >= left && e.y >= top) {
                    armed = true
                    handler.postDelayed(fire, HOLD_MS)
                    return true
                }
                armed = false
                return false
            }
            MotionEvent.ACTION_MOVE -> {
                if (!armed) return false
                if (e.x < left || e.y < top) cancel()
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                val owned = armed
                cancel()
                return owned
            }
        }
        return false
    }

    private fun cancel() {
        handler.removeCallbacks(fire)
        armed = false
    }

    private fun showPin() {
        armed = false
        val input = EditText(activity).apply {
            inputType = InputType.TYPE_CLASS_NUMBER or
                InputType.TYPE_NUMBER_VARIATION_PASSWORD
            hint = activity.getString(R.string.kiosk_pin_hint)
        }
        AlertDialog.Builder(activity)
            .setTitle(R.string.kiosk_pin_title)
            .setMessage(R.string.kiosk_pin_message)
            .setView(input)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                val prefs = activity.getSharedPreferences(
                    "aidock_settings", Activity.MODE_PRIVATE,
                )
                val pin = prefs.getString("exit_pin", DEFAULT_PIN) ?: DEFAULT_PIN
                if (input.text.toString() == pin) {
                    activity.startActivity(
                        Intent(activity, SettingsActivity::class.java),
                    )
                } else {
                    Toast.makeText(
                        activity, R.string.kiosk_pin_wrong, Toast.LENGTH_SHORT,
                    ).show()
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    companion object {
        private const val HOLD_MS = 5_000L
        private const val CORNER_DP = 72

        /** Documented default; Install-Dock.ps1 provisions a real PIN. */
        const val DEFAULT_PIN = "1234"
    }
}

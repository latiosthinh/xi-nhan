package dev.xperia.aidock.ui

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.app.Activity
import android.graphics.Color
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import dev.xperia.aidock.data.NotificationItem

class Banner(
    private val activity: Activity,
    private val host: FrameLayout,
    private val onTap: (NotificationItem) -> Unit,
) {
    var onSessionTap: ((String) -> Unit)? = null

    private val handler = Handler(Looper.getMainLooper())
    private var current: NotificationItem? = null
    private val density = activity.resources.displayMetrics.density

    private fun dp(v: Int): Int = (v * density + 0.5f).toInt()

    // G20: the banner keeps its larger creature — the prototype's 72x56 dp
    // creature box with the BANNER placement rule (torso ~52 dp).
    internal val clawd = ClawdView(activity).apply {
        placement = Placement.BANNER
        layoutParams = LinearLayout.LayoutParams(dp(72), dp(56))
    }

    private val titleText = TextView(activity).apply {
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
        setTextColor(Theme.TEXT)
        maxLines = 1
        typeface = Type.w500()
        letterSpacing = Type.LS_NAME
    }

    private val detailText = TextView(activity).apply {
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
        setTextColor(Theme.TEXT2)
        maxLines = 1
        ellipsize = android.text.TextUtils.TruncateAt.END
    }

    private val nowText = TextView(activity).apply {
        text = I18n.t.bannerNow
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
        setTextColor(Theme.TEXT)
        maxLines = 1
        gravity = Gravity.END
        typeface = Type.w400()
    }

    private val tapHint = TextView(activity).apply {
        text = I18n.t.bannerTapHint
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
        setTextColor(Theme.TEXT2)
        maxLines = 1
        gravity = Gravity.END
    }

    private val view: LinearLayout = LinearLayout(activity).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        visibility = View.GONE
        setPadding(dp(14), 0, dp(14), 0)
        background = activity.getDrawable(dev.xperia.aidock.R.drawable.banner_bg)
        layoutParams = FrameLayout.LayoutParams(
            dp(452),
            dp(58),
            Gravity.CENTER_HORIZONTAL or Gravity.TOP,
        ).apply {
            topMargin = dp(8)
        }
        isClickable = true
        isFocusable = true
    }

    init {
        view.addView(clawd)

        val middle = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_VERTICAL
            addView(titleText)
            addView(detailText)
        }
        view.addView(
            middle,
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = dp(12)
            },
        )

        val right = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
            addView(nowText)
            addView(tapHint)
        }
        view.addView(
            right,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                marginStart = dp(12)
            },
        )

        host.addView(view)
        view.setOnClickListener {
            val n = current ?: return@setOnClickListener
            val sessionTap = onSessionTap
            if (sessionTap != null) sessionTap(n.sessionId) else onTap(n)
        }
    }

    fun show(
        n: NotificationItem,
        isHistorical: Boolean = false,
        soundOn: Boolean = true,
        wake: Boolean = true,
    ): Boolean {
        if (!ScreenStates.shouldAnnounce(isHistorical)) return false
        current = n
        clawd.setAnimation(ScreenStates.bannerAnimation(n.kind))
        titleText.text = ScreenStates.bannerTitle(n)
        detailText.text = ScreenStates.bannerDetail(n)
        view.animate().cancel()
        view.animate().setListener(null)
        view.animate().setUpdateListener(null)
        view.visibility = View.VISIBLE
        view.alpha = 0f
        view.animate().alpha(1f).setDuration(150)
            // Fade-in end (alpha 1): the banner now fully covers whatever sits
            // under it, so covered creatures leave the clock. While alpha < 1
            // they are partially visible and must keep animating.
            .withEndAction { ClawdView.refreshAttachedClocks() }
            .start()
        Log.i("aidock-banner", "banner draw event=${n.id}")
        handler.removeCallbacks(hideRunnable)
        handler.postDelayed(hideRunnable, SHOW_MS)
        if (soundOn) {
            Log.i("aidock-banner", "sound dispatch event=${n.id}")
            SoundPlayer.play(activity)
        }
        if (wake) Theme.pulseScreenOn(activity.window)
        return true
    }

    private val hideRunnable = Runnable {
        var resumed = false
        view.animate().alpha(0f).setDuration(200)
            .setUpdateListener {
                // First translucent frame: creatures under this banner become
                // partially visible and must resume animating.
                if (!resumed) {
                    resumed = true
                    ClawdView.refreshAttachedClocks()
                }
            }
            .setListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    view.visibility = View.GONE
                    view.alpha = 1f
                    view.animate().setListener(null)
                    view.animate().setUpdateListener(null)
                    ClawdView.refreshAttachedClocks()
                }
            }).start()
    }

    fun destroy() {
        handler.removeCallbacks(hideRunnable)
        host.removeView(view)
    }

    companion object {
        private const val SHOW_MS = 8_000L
    }
}

object BannerHost {
    private var hostActivity: Activity? = null
    private var hostBanner: Banner? = null

    fun register(activity: Activity, banner: Banner) {
        hostActivity = activity
        hostBanner = banner
    }

    fun unregister(activity: Activity) {
        if (hostActivity !== activity) return
        hostActivity = null
        hostBanner = null
    }

    fun show(
        from: Activity,
        n: NotificationItem,
        soundOn: Boolean,
        isHistorical: Boolean = false,
        wake: Boolean = true,
    ): Boolean {
        if (from !== hostActivity) return false
        val banner = hostBanner ?: return false
        return banner.show(n, isHistorical, soundOn, wake)
    }
}

internal fun letterTile(context: android.content.Context, letter: String, color: Int): TextView {
    return TextView(context).apply {
        text = letter.uppercase()
        textSize = 20f
        typeface = android.graphics.Typeface.DEFAULT_BOLD
        setTextColor(Color.WHITE)
        gravity = Gravity.CENTER
        background = android.graphics.drawable.GradientDrawable().apply {
            shape = android.graphics.drawable.GradientDrawable.RECTANGLE
            cornerRadius = 10f * context.resources.displayMetrics.density
            setColor(color)
        }
    }
}

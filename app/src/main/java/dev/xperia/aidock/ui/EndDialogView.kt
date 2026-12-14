package dev.xperia.aidock.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.text.SpannableString
import android.text.Spanned
import android.text.TextUtils
import android.text.style.ForegroundColorSpan
import android.text.style.StyleSpan
import android.util.AttributeSet
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import dev.xperia.aidock.data.BgKind
import dev.xperia.aidock.data.Session
import dev.xperia.aidock.data.SessionState
import android.view.ViewGroup

/**
 * G8 modal end dialog (full-screen overlay): dims the whole screen (#050608
 * at 72%) and centres a 340 dp card — red power icon in a 40 dp circle, the
 * title "End this session on <host>?", the "<title> · <project>" sub-line,
 * the body sentence, and Cancel / End session buttons (38 dp, radius 10).
 * A tap on the dim layer (outside the card) or system back cancels via
 * [onCancel] — no end call; "End session" fires [onConfirm]. The host mirrors
 * every transition into the pure [EndDialog] state machine.
 */
class EndDialogView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : FrameLayout(context, attrs) {

    private val titleText = TextView(context)
    private val subText = TextView(context)
    private val bodyText = TextView(context)
    private val confirmText = TextView(context)
    private val iconCircle = FrameLayout(context)
    private val iconGlyph = GlyphView(context, GlyphView.Glyph.POWER)

    /** Cancel tap / tap outside the card (system back is handled by the host). */
    var onCancel: (() -> Unit)? = null

    /** "End session" tap. */
    var onConfirm: (() -> Unit)? = null

    init {
        setBackgroundColor(DIALOG_DIM_COLOR) // #050608 at 72% alpha
        setOnClickListener { onCancel?.invoke() }

        val card = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            isClickable = true // taps on the card never cancel
            background = GradientDrawable().apply {
                cornerRadius = dp(8).toFloat()
                setColor(Theme.DIALOG_BG)
                setStroke(dp(1), Theme.BORDER_SOFT)
            }
            setPadding(dp(16), dp(16), dp(16), dp(16))
        }

        iconCircle.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(Theme.RED_BG)
        }
        iconCircle.addView(iconGlyph, FrameLayout.LayoutParams(dp(20), dp(20), Gravity.CENTER))
        titleText.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15f)
        titleText.setTextColor(Theme.TEXT)
        // Fix round 3: wrap to 2 lines — a real host name like
        // "MY-PC" must not ellipsize the title.
        titleText.maxLines = 2
        titleText.ellipsize = TextUtils.TruncateAt.END
        titleText.typeface = Type.w500()
        titleText.letterSpacing = Type.LS_NAME
        subText.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11.5f)
        subText.setTextColor(Theme.TEXT2)
        subText.maxLines = 1
        subText.ellipsize = TextUtils.TruncateAt.END
        subText.fontFeatureSettings = "tnum"
        val header = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(iconCircle, LinearLayout.LayoutParams(dp(40), dp(40)))
            addView(
                LinearLayout(context).apply {
                    orientation = LinearLayout.VERTICAL
                    addView(titleText, LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT,
                    ))
                    addView(subText, LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT,
                    ).apply { topMargin = dp(3) })
                },
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginStart = dp(12)
                },
            )
        }
        card.addView(header, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT,
        ))

        bodyText.apply {
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11.5f)
            setTextColor(Theme.TEXT_X)
            setLineSpacing(0f, 1.35f)
        }
        card.addView(bodyText, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT,
        ).apply { topMargin = dp(12) })

        val cancel = TextView(context).apply {
            text = END_DIALOG_CANCEL
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13f)
            setTextColor(Theme.TEXT)
            gravity = Gravity.CENTER
            typeface = Type.w500()
            background = GradientDrawable().apply {
                cornerRadius = dp(6).toFloat()
                setColor(Theme.BTN_SURFACE)
                setStroke(dp(1), Theme.BORDER_SOFT)
            }
            setOnClickListener { onCancel?.invoke() }
        }
        val confirm = confirmText.apply {
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13f)
            setTextColor(Theme.BG)
            gravity = Gravity.CENTER
            typeface = Type.w500()
            background = GradientDrawable().apply {
                cornerRadius = dp(6).toFloat()
                setColor(Theme.RED)
            }
            setOnClickListener { onConfirm?.invoke() }
        }
        val buttons = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(cancel, LinearLayout.LayoutParams(0, dp(38), 1f))
            addView(confirm, LinearLayout.LayoutParams(0, dp(38), 1f).apply { marginStart = dp(8) })
        }
        card.addView(buttons, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, dp(38),
        ).apply { topMargin = dp(12) })

        addView(card, FrameLayout.LayoutParams(dp(340), FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.CENTER))
        visibility = GONE
    }

    /**
     * Open for one session: title "End this session on <host>?", "<title> · <project>".
     * [body] null hides the body sentence; [danger] false uses the neutral accent
     * (the "Start a new session" variant) instead of the red End styling.
     */
    fun show(
        title: String,
        sub: String,
        body: String? = END_DIALOG_BODY,
        confirm: String = END_DIALOG_CONFIRM,
        danger: Boolean = true,
    ) {
        val accent = if (danger) Theme.RED else Theme.ACCENT
        Theme.setText(titleText, title)
        Theme.setText(subText, sub)
        bodyText.visibility = if (body == null) GONE else VISIBLE
        if (body != null) Theme.setText(bodyText, body)
        Theme.setText(confirmText, confirm)
        (confirmText.background as GradientDrawable).setColor(accent)
        (iconCircle.background as GradientDrawable)
            .setColor(if (danger) Theme.RED_BG else Theme.BTN_SURFACE)
        iconGlyph.strokeColor = accent
        visibility = VISIBLE
    }

    fun hide() {
        visibility = GONE
    }

    private fun dp(v: Int): Int = Theme.dp(v, this)

    private companion object {
        /** #050608 at 72% alpha. */
        val DIALOG_DIM_COLOR = android.graphics.Color.argb(184, 5, 6, 8)
    }
}


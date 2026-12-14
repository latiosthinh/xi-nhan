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

/** Bind-cache sentinel: "never bound yet", distinct from a bound null. */
private val UNBOUND = Any()

/** G27 tab strip: the tab cell plus its three styled parts (F7: diffed fields). */
private class TabViews(
    val tab: RailTab,
    val cell: LinearLayout,
    val label: TextView,
    val pill: TextView,
    val underline: View,
) {
    // UNBOUND, not null: the first bind must always write, even a null pill.
    var boundLabel: Any? = UNBOUND
    var boundColor: Any? = UNBOUND
    var boundUnderline: Any? = UNBOUND
    var boundPill: Any? = UNBOUND
    var boundDesc: Any? = UNBOUND
    var boundEnabled: Any? = UNBOUND
}

/** G27 running row: the row plus the fields a rebind updates (F7: diffed). */
private class BgRowViews(
    val root: LinearLayout,
    val title: TextView,
    val model: TextView,
    val time: TextView,
) {
    var bound: BgRowModel? = null
}

/**
 * F7: one reused chip slot — icon (or dot) + text fields updated in place;
 * a chip group is never rebuilt.
 */
private class RailChipSlot(
    val root: LinearLayout,
    val icon: StateIconView,
    val dot: View,
    val text: TextView,
) {
    var dotColor: Int? = null
}

/**
 * One-line flow for the Sessions count chips (dot + 10.5 sp text, 8 dp
 * gaps). V12: NEVER wraps — with the 24 dp tab strip the ~90 dp stat cell
 * has no room for stacked chip lines (the second line clipped at the row
 * bottom). On overflow each chip shrinks to an equal width share: its dot
 * stays and the label ellipsizes (maxLines = 1).
 */
private class ChipFlow(context: Context) : ViewGroup(context) {
    private val hGap = Theme.dp(8, this)

    /** F7: reused chip slots (see [RailChipSlot]). */
    val chipSlots = ArrayList<RailChipSlot>()

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val maxW = MeasureSpec.getSize(widthMeasureSpec)
        val n = childCount
        var total = hGap * maxOf(0, n - 1)
        var lineH = 0
        for (i in 0 until n) {
            val c = getChildAt(i)
            measureChild(c, widthMeasureSpec, heightMeasureSpec)
            total += c.measuredWidth
            lineH = maxOf(lineH, c.measuredHeight)
        }
        if (n > 0 && total > maxW) {
            // Single line: shrink every chip to an equal share so its label
            // ellipsizes instead of wrapping (or spilling past the cell).
            val share = (maxW - hGap * (n - 1)) / n
            total = maxW
            lineH = 0
            for (i in 0 until n) {
                val c = getChildAt(i)
                c.measure(
                    MeasureSpec.makeMeasureSpec(share, MeasureSpec.EXACTLY),
                    MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED),
                )
                lineH = maxOf(lineH, c.measuredHeight)
            }
        }
        setMeasuredDimension(
            resolveSize(total, widthMeasureSpec),
            resolveSize(lineH, heightMeasureSpec),
        )
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        var x = 0
        for (i in 0 until childCount) {
            val c = getChildAt(i)
            c.layout(x, 0, x + c.measuredWidth, c.measuredHeight)
            x += c.measuredWidth + hGap
        }
    }
}

/**
 * G26 v46 panel surface in ONE static drawable (no per-frame shader, no extra
 * view layer): a [GradientDrawable] ramp fill ([panelRampColors] via
 * setColors, TOP_BOTTOM) with the 1 dp border, plus the 2 dp top accent drawn
 * as a rounded-rect∩top-strip path so it never sticks out of the corners.
 * The 1 dp inner top highlight from the design is deliberately omitted.
 */
private class PanelBackground(
    radiusPx: Int,
    strokePx: Int,
    strokeColor: Int,
    accentHeightPx: Int,
    accentColor: Int,
) : Drawable() {

    private val fill = GradientDrawable().apply {
        cornerRadius = radiusPx.toFloat()
        orientation = GradientDrawable.Orientation.TOP_BOTTOM
        setColors(panelRampColors())
        setStroke(strokePx, strokeColor)
    }
    private val accentPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = accentColor
    }
    private val accentPath = Path()
    private val stripPath = Path()
    private val roundRect = RectF()
    private val strip = RectF()
    private val radius = radiusPx.toFloat()
    private val accentH = accentHeightPx.toFloat()

    override fun onBoundsChange(bounds: Rect) {
        fill.bounds = bounds
    }

    override fun draw(canvas: Canvas) {
        fill.draw(canvas)
        val w = bounds.width().toFloat()
        val h = bounds.height().toFloat()
        if (w <= 0f || h <= 0f) return
        roundRect.set(0f, 0f, w, h)
        strip.set(0f, 0f, w, accentH)
        accentPath.reset()
        accentPath.addRoundRect(roundRect, radius, radius, Path.Direction.CW)
        stripPath.reset()
        stripPath.addRect(strip, Path.Direction.CW)
        if (accentPath.op(stripPath, Path.Op.INTERSECT)) {
            canvas.drawPath(accentPath, accentPaint)
        }
    }

    override fun setAlpha(alpha: Int) {
        accentPaint.alpha = alpha
        fill.alpha = alpha
    }

    override fun setColorFilter(cf: ColorFilter?) {
        accentPaint.colorFilter = cf
        fill.setColorFilter(cf)
    }

    @Deprecated("Deprecated in android.graphics.drawable.Drawable")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}

/**
 * Right panel (214 dp) for the G8 interaction model: the selected PROJECT at
 * the projects home ("N sessions · <State> · <ago>", activity,
 * 2x3 project stat grid, Show on PC + Sessions) or the selected SESSION inside
 * a project (same header/stats as the C7 rail, Show on PC + End). The end
 * flow is the G8 modal dialog (see [EndDialogView]); this view has no inline
 * confirm row. Everything fits 1920x1080 with no scrolling and no clipping
 * (C5.1): the stat block absorbs slack via weight. Selection semantics stay
 * with the caller; button taps are reported through [setOnOpenClick] /
 * [setOnSessionsClick] / [setOnEndClick].
 */
class SessionRailView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : LinearLayout(context, attrs) {

    private val eyebrowText = TextView(context)
    private val titleText = TextView(context)
    /** U2 status line row: "pre · " + icon + "<State> · <ago>". */
    private val statusRow = LinearLayout(context)
    private val statusPreText = TextView(context)
    private val statusIcon = StateIconView(context, StateIcon.IDLE)
    private val statusText = TextView(context)
    private val statLabels = ArrayList<TextView>(6)
    private val statValues = ArrayList<TextView>(6)
    private val statChipFlows = ArrayList<ChipFlow>(6)
    private val actionRow = LinearLayout(context)
    private val showButton = LinearLayout(context)
    private val sessionsButton = LinearLayout(context)
    private val endButton = LinearLayout(context)

    // G27 tab strip + tab content (Details | Agents | Tasks). One rail, one
    // strip: the open tab lives in [tabState] across rebinds.
    private val tabStrip = FrameLayout(context)
    private val contentWrap = FrameLayout(context)
    private val detailsWrap = LinearLayout(context).apply { orientation = VERTICAL }
    private val agentsWrap = LinearLayout(context).apply { orientation = VERTICAL }
    private val tasksWrap = LinearLayout(context).apply { orientation = VERTICAL }
    private val tabState = RailTabState()
    private val tabViews = ArrayList<TabViews>(3)
    private val agentSlots = ArrayList<BgRowViews>(MAX_BG_ROWS)
    private val taskSlots = ArrayList<BgRowViews>(MAX_BG_ROWS)
    private val agentsOverflow = TextView(context)
    private val tasksOverflow = TextView(context)
    private var boundAgents = BgRowsModel(emptyList(), 0, null)
    private var boundTasks = BgRowsModel(emptyList(), 0, null)
    /** F7: the tab whose pane visibility is already applied. */
    private var boundOpenTab: RailTab? = null

    private var openClick: (() -> Unit)? = null
    private var sessionsClick: (() -> Unit)? = null
    private var endClick: (() -> Unit)? = null

    /** "Show on PC" tapped (project level: opens/focuses the top session). */
    fun setOnOpenClick(l: (() -> Unit)?) {
        openClick = l
    }

    /** Sessions button (project level): opens the project's session list. */
    fun setOnSessionsClick(l: (() -> Unit)?) {
        sessionsClick = l
    }

    /** End button (session level): the host opens the modal end dialog. */
    fun setOnEndClick(l: (() -> Unit)?) {
        endClick = l
    }

    /** Session level: the selected session (G8: Show on PC + End). */
    fun bindSession(session: Session?, hostName: String?, nowMs: Long, offline: Boolean) {
        val project = session?.let { SessionPresentation.projectFolder(it.project) }.orEmpty()
        if (session == null) {
            eyebrowText.visibility = GONE
            Theme.setText(titleText, "—")
            Theme.setText(statusPreText, "")
            statusIcon.visibility = GONE
            resetStatus()
            statusText.text = "—"
            for (i in statValues.indices) {
                Theme.setText(statValues[i], "—")
                setChips(i, emptyList())
            }
        } else {
            eyebrowText.visibility = VISIBLE
            Theme.setText(eyebrowText, RAIL_EYEBROW_SESSION)
            val m = SessionPresentation.sessionModel(session, nowMs)
            Theme.setText(titleText, m.title)
            val r = railStatus(m)
            bindStatus(statusPre(r.pre), r.label, r.labelColor, r.agoText, r.icon)
            for ((i, cell) in railStats(m).withIndex()) {
                Theme.setText(statLabels[i], RAIL_STAT_LABELS[i])
                Theme.setText(statValues[i], cell.value)
                setChips(i, cell.chips)
            }
        }
        val enabled = session != null && !offline
        showButton.contentDescription = I18n.t.showOnPc(project)
        endButton.contentDescription = I18n.t.endOnPc(project)
        showButton.isEnabled = enabled
        showButton.alpha = if (enabled) 1f else 0.4f
        endButton.visibility = VISIBLE
        endButton.isEnabled = enabled
        endButton.alpha = if (enabled) 1f else 0.4f
        sessionsButton.visibility = GONE
        // G26: the whole panel dims like the tiles when the link is down.
        alpha = if (offline) OFFLINE_PANEL_ALPHA else 1f
        // G27 tabs/rows for the session's own bg (running items only).
        boundAgents = if (session == null) BgRowsModel(emptyList(), 0, null)
        else bgRows(listOf(session), agents = true, nowMs = nowMs)
        boundTasks = if (session == null) BgRowsModel(emptyList(), 0, null)
        else bgRows(listOf(session), agents = false, nowMs = nowMs)
        tabState.bind("session:${session?.opaqueId.orEmpty()}", boundAgents.total, boundTasks.total)
        refreshTabs()
    }

    /** Project level: the selected project (G8: Show on PC + Sessions, no End). */
    fun bindProject(project: ProjectPanel?, hostName: String?, offline: Boolean) {
        if (project == null) {
            eyebrowText.visibility = GONE
            Theme.setText(titleText, "—")
            Theme.setText(statusPreText, "")
            statusIcon.visibility = GONE
            resetStatus()
            statusText.text = "—"
            for (i in statValues.indices) {
                Theme.setText(statValues[i], "—")
                setChips(i, emptyList())
            }
        } else {
            eyebrowText.visibility = VISIBLE
            Theme.setText(eyebrowText, RAIL_EYEBROW_PROJECT)
            Theme.setText(titleText, project.name)
            val p = project.status
            bindStatus(projectStatusPre(p), p.label, p.labelColor, p.agoText, p.icon)
            for ((i, cell) in project.stats.withIndex()) {
                Theme.setText(statLabels[i], cell.label)
                Theme.setText(statValues[i], cell.value)
                setChips(i, cell.chips)
            }
        }
        val enabled = project != null && !offline
        showButton.contentDescription = I18n.t.showOnPc(project?.name.orEmpty())
        sessionsButton.contentDescription = I18n.t.showSessionsOf(project?.name.orEmpty())
        showButton.isEnabled = enabled
        showButton.alpha = if (enabled) 1f else 0.4f
        endButton.visibility = GONE
        sessionsButton.visibility = VISIBLE
        sessionsButton.isEnabled = enabled
        sessionsButton.alpha = if (enabled) 1f else 0.4f
        // G26: the whole panel dims like the tiles when the link is down.
        alpha = if (offline) OFFLINE_PANEL_ALPHA else 1f
        // G27 tabs/rows: every session of the project (title-prefixed when
        // the project has more than one session), already built upstream.
        boundAgents = project?.agents ?: BgRowsModel(emptyList(), 0, null)
        boundTasks = project?.tasks ?: BgRowsModel(emptyList(), 0, null)
        tabState.bind("project:${project?.name.orEmpty()}", boundAgents.total, boundTasks.total)
        refreshTabs()
    }

    private fun statusPre(pre: String): String = if (pre.isEmpty()) "" else "$pre · "

    /** F7: the last written status span + its parts (tick re-renders the ago). */
    private var statusSpan: StatusSpan? = null
    private var statusLabel: String? = null
    private var statusColor: Int = 0

    private fun resetStatus() {
        statusSpan = null
        statusLabel = null
    }

    /**
     * U2 status row: [preText] is the ALREADY-suffixed prefix ("pre · " /
     * "N sessions · " — see [statusPre] and [projectStatusPre]), then the
     * optional state glyph and "<State> · <ago>". F7: the styled span is
     * rewritten only when its text or colour actually changes.
     */
    private fun bindStatus(
        preText: String,
        label: String,
        labelColor: Int,
        agoText: String,
        icon: StateIcon?,
    ) {
        Theme.setText(statusPreText, preText)
        if (icon == null) {
            statusIcon.visibility = GONE
        } else {
            statusIcon.visibility = VISIBLE
            statusIcon.icon = icon
        }
        applyStatusText(label, labelColor, agoText)
    }

    /** F7: the status span write gate — text AND colour, never a blind rewrite. */
    private fun applyStatusText(label: String, labelColor: Int, agoText: String) {
        val span = StatusSpan("$label · $agoText", labelColor)
        if (!statusSpanWriteNeeded(statusSpan, span)) return
        statusSpan = span
        statusLabel = label
        statusColor = labelColor
        statusText.text = spannedStatus(label, labelColor, agoText)
    }

    /**
     * F2: the tick's time-label pass — the status "ago", one stat value and
     * the OPEN tab's running-row times. Nothing structural is rebound and a
     * hidden tab's rows are never written.
     */
    fun refreshTimes(
        statusAgo: String,
        statText: String,
        statIndex: Int,
        agents: BgRowsModel,
        tasks: BgRowsModel,
    ) {
        statusLabel?.let { applyStatusText(it, statusColor, statusAgo) }
        if (statIndex in statValues.indices) Theme.setText(statValues[statIndex], statText)
        boundAgents = agents
        boundTasks = tasks
        when (tabState.open) {
            RailTab.AGENTS -> bindRows(agentSlots, agentsOverflow, boundAgents)
            RailTab.TASKS -> bindRows(taskSlots, tasksOverflow, boundTasks)
            RailTab.DETAILS -> Unit
        }
    }

    // ponytail: StyleSpan(Typeface) is API 28+; the state word renders bold 700
    // instead of the v6 weight 600 on this minSdk 26 build.
    private fun spannedStatus(label: String, labelColor: Int, agoText: String): CharSequence {
        val full = "$label · $agoText"
        val end = label.length
        val span = SpannableString(full)
        span.setSpan(StyleSpan(Typeface.BOLD), 0, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        span.setSpan(ForegroundColorSpan(labelColor), 0, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        return span
    }

    /**
     * G12 Sessions row: count chips replace the value text (v6). F7: the chip
     * group is never rebuilt — kept slots update their individual fields and
     * slots are only added/dropped at the tail (the signature keeps unchanged
     * groups to zero writes). U2: icon chips render state glyph + count (no
     * word, so nothing ever ellipsizes away); word chips keep the dot + text.
     */
    private fun setChips(index: Int, chips: List<RailChip>) {
        val flow = statChipFlows[index]
        val sig = chips.joinToString("|") { "${it.text}/${it.color}/${it.weight}/${it.icon}/${it.desc}" }
        if (flow.tag == sig) return
        flow.tag = sig
        val show = chips.isNotEmpty()
        if (statValues[index].visibility != (if (show) GONE else VISIBLE)) {
            statValues[index].visibility = if (show) GONE else VISIBLE
        }
        if (flow.visibility != (if (show) VISIBLE else GONE)) {
            flow.visibility = if (show) VISIBLE else GONE
        }
        syncChipSlots(flow, chips)
    }

    /** F7: reuse the flow's chip slots; update fields instead of replacing the group. */
    private fun syncChipSlots(flow: ChipFlow, chips: List<RailChip>) {
        val slots = flow.chipSlots
        while (slots.size > chips.size) {
            flow.removeView(slots.removeAt(slots.size - 1).root)
        }
        while (slots.size < chips.size) {
            val slot = railChipSlot()
            slots.add(slot)
            flow.addView(slot.root, ViewGroup.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
        }
        for ((i, c) in chips.withIndex()) updateChipSlot(slots[i], c)
    }

    /** One stat chip slot: 11 dp glyph / 6 dp dot / 10.5 dp text (4 dp gap). */
    private fun railChipSlot(): RailChipSlot {
        val icon = StateIconView(context, StateIcon.IDLE, sizeDp = 11)
        val dot = View(context).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.TRANSPARENT)
            }
        }
        val text = TextView(context).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 10.5f)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            includeFontPadding = false
            fontFeatureSettings = "tnum"
        }
        val root = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(icon, LayoutParams(dp(11), dp(11)))
            addView(dot, LayoutParams(dp(6), dp(6)))
            addView(
                text,
                LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                    marginStart = dp(4)
                },
            )
        }
        return RailChipSlot(root, icon, dot, text)
    }

    /** F7: per-field slot update — no view is recreated. */
    private fun updateChipSlot(slot: RailChipSlot, c: RailChip) {
        val icon = c.icon
        if (icon != null) {
            if (slot.icon.visibility != VISIBLE) slot.icon.visibility = VISIBLE
            if (slot.dot.visibility != GONE) slot.dot.visibility = GONE
            slot.icon.icon = icon
            slot.icon.color = c.color
            slot.icon.desc = c.desc
        } else {
            if (slot.icon.visibility != GONE) slot.icon.visibility = GONE
            if (slot.dot.visibility != VISIBLE) slot.dot.visibility = VISIBLE
            if (slot.dotColor != c.color) {
                slot.dotColor = c.color
                (slot.dot.background as? GradientDrawable)?.setColor(c.color)
            }
        }
        if (c.text.isNotEmpty()) {
            if (slot.text.visibility != VISIBLE) slot.text.visibility = VISIBLE
            Theme.setText(slot.text, c.text)
            if (slot.text.currentTextColor != c.color) slot.text.setTextColor(c.color)
            val tf = if (c.weight >= 500) Type.w500() else Type.w400()
            if (slot.text.typeface != tf) slot.text.typeface = tf
        } else if (slot.text.visibility != GONE) {
            slot.text.visibility = GONE
        }
    }

    init {
        orientation = VERTICAL
        clipToPadding = false
        // G26 v46 surface: ramp fill + warm border + 2 dp top accent, one
        // static drawable (tiles keep their 6 dp radius).
        background = PanelBackground(
            radiusPx = dp(RAIL_PANEL_RADIUS_DP),
            strokePx = dp(1),
            strokeColor = Theme.PANEL_BORDER,
            accentHeightPx = dp(RAIL_ACCENT_HEIGHT_DP),
            accentColor = Theme.ORANGE,
        )
        // G26: 12 top (the eyebrow clears the accent bar), 12 sides, 8 bottom.
        setPadding(dp(12), dp(RAIL_PANEL_TOP_PADDING_DP), dp(12), dp(8))

        // G26 eyebrow (v46): 9 sp bold uppercase, 0.12 em tracking, orange.
        eyebrowText.setTextSize(TypedValue.COMPLEX_UNIT_DIP, RAIL_EYEBROW_SP)
        eyebrowText.setTextColor(Theme.ORANGE)
        eyebrowText.typeface = Type.w400()
        eyebrowText.letterSpacing = 0.12f
        eyebrowText.maxLines = 1
        eyebrowText.includeFontPadding = false

        // G26: no Clawd in the panel header (RAIL_HEADER) - 17 sp bold title.
        titleText.setTextSize(TypedValue.COMPLEX_UNIT_DIP, RAIL_HEADER.titleSp)
        titleText.setTextColor(Theme.TEXT)
        titleText.maxLines = RAIL_HEADER.titleMaxLines
        titleText.ellipsize = TextUtils.TruncateAt.END
        titleText.setLineSpacing(0f, RAIL_HEADER.titleLineHeight)
        titleText.includeFontPadding = false
        titleText.typeface = Type.w500()
        titleText.letterSpacing = Type.LS_NAME

        statusPreText.setTextSize(TypedValue.COMPLEX_UNIT_DIP, RAIL_HEADER.statusSp)
        statusPreText.setTextColor(Theme.TEXT2)
        statusPreText.maxLines = 1
        statusPreText.ellipsize = TextUtils.TruncateAt.END
        statusPreText.includeFontPadding = false
        statusPreText.fontFeatureSettings = "tnum"

        statusText.setTextSize(TypedValue.COMPLEX_UNIT_DIP, RAIL_HEADER.statusSp)
        statusText.setTextColor(Theme.TEXT2)
        statusText.maxLines = 1
        statusText.ellipsize = TextUtils.TruncateAt.END
        statusText.includeFontPadding = false
        statusText.fontFeatureSettings = "tnum"

        // U2: the animated state glyph sits between "pre · " and the state
        // word (Waiting/Done lines hide it and read exactly as before).
        statusRow.orientation = HORIZONTAL
        statusRow.gravity = Gravity.CENTER_VERTICAL
        statusRow.addView(statusPreText, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
        statusRow.addView(statusIcon, LayoutParams(dp(11), dp(11)).apply {
            marginStart = dp(3)
            marginEnd = dp(3)
        })
        statusRow.addView(statusText, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))

        val texts = LinearLayout(context).apply {
            orientation = VERTICAL
            gravity = Gravity.CENTER_VERTICAL
            addView(eyebrowText, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
            addView(titleText, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(3)
            })
            addView(statusRow, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(3)
            })
        }
        val header = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(texts, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        }
        addView(header, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))

        // G27 tab strip (panel-v51): 24 dp under the title block, 14 dp
        // between tabs, 1 dp #33261F bottom rule with the selected tab's
        // 2 dp #D97757 underline flush on it.
        buildTabStrip()
        addView(tabStrip, LayoutParams(LayoutParams.MATCH_PARENT, dp(24)).apply {
            topMargin = dp(6)
        })

        // Stats: 2x3 grid. The block takes the slack
        // (weight) so the action row stays pinned and nothing clips at
        // 1920x1080 (C5.1).
        val stats = LinearLayout(context).apply {
            orientation = VERTICAL
            for (row in 0 until 3) {
                val rowView = LinearLayout(context).apply {
                    orientation = HORIZONTAL
                    for (col in 0 until 2) {
                        addView(
                            statCell(
                                RAIL_STAT_LABELS[row * 2 + col],
                                // Row 0's band reaches up to the tab underline (the grid's topMargin).
                                topBandDp = if (row == 0) RAIL_STATS_TOP_MARGIN_DP else 0,
                            ),
                            LayoutParams(0, LayoutParams.MATCH_PARENT, 1f).apply {
                                if (col > 0) marginStart = dp(10)
                            },
                        )
                    }
                }
                addView(rowView, LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f))
            }
        }
        // G27 content area: Details (stats — the activity line is gone, the
        // grid takes the slack) / Agents rows / Tasks rows, one visible at a
        // time. The action row below stays put in all three tabs (panel-v51).
        detailsWrap.addView(stats, LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f).apply {
            topMargin = dp(RAIL_STATS_TOP_MARGIN_DP)
        })
        buildBgRows(agentsWrap, agentSlots, agentsOverflow)
        buildBgRows(tasksWrap, taskSlots, tasksOverflow)
        contentWrap.addView(detailsWrap, FrameLayout.LayoutParams(
            LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT,
        ))
        contentWrap.addView(agentsWrap, FrameLayout.LayoutParams(
            LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT,
        ).apply { topMargin = dp(RAIL_TABS_CONTENT_TOP_GAP_DP) })
        contentWrap.addView(tasksWrap, FrameLayout.LayoutParams(
            LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT,
        ).apply { topMargin = dp(RAIL_TABS_CONTENT_TOP_GAP_DP) })
        addView(contentWrap, LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f))

        // ---- action row: Show on PC (flex 1) + Sessions (52) / End (52)
        val showIcon = MonitorIconView(context).apply {
            strokeColor = Theme.BG
            playMark = true
        }
        showButton.orientation = HORIZONTAL
        showButton.gravity = Gravity.CENTER
        showButton.background = GradientDrawable().apply {
            cornerRadius = dp(5).toFloat()
            setColor(Theme.TEXT)
        }
        showButton.addView(showIcon, LayoutParams(dp(20), dp(20)))
        showButton.setOnClickListener { openClick?.invoke() }

        // G8 project level: Sessions opens the project's session list.
        sessionsButton.orientation = HORIZONTAL
        sessionsButton.gravity = Gravity.CENTER
        sessionsButton.background = GradientDrawable().apply {
            cornerRadius = dp(5).toFloat()
            setColor(Theme.BTN_SURFACE)
            setStroke(dp(1), Theme.BORDER_SOFT)
        }
        sessionsButton.addView(
            GlyphView(context, GlyphView.Glyph.LIST).apply { strokeColor = Theme.TEXT },
            LayoutParams(dp(19), dp(19)),
        )
        sessionsButton.setOnClickListener { sessionsClick?.invoke() }

        endButton.orientation = HORIZONTAL
        endButton.gravity = Gravity.CENTER
        endButton.background = GradientDrawable().apply {
            cornerRadius = dp(5).toFloat()
            setColor(Theme.END_BG)
            setStroke(dp(1), Theme.END_BORDER)
        }
        endButton.addView(
            GlyphView(context, GlyphView.Glyph.POWER).apply { strokeColor = Theme.RED },
            LayoutParams(dp(18), dp(18)),
        )
        // G8: End opens the modal dialog (the host wires [setOnEndClick]).
        endButton.setOnClickListener { endClick?.invoke() }

        actionRow.orientation = HORIZONTAL
        actionRow.addView(showButton, LayoutParams(0, dp(36), 1f))
        actionRow.addView(sessionsButton, LayoutParams(dp(52), dp(36)).apply { marginStart = dp(8) })
        actionRow.addView(endButton, LayoutParams(dp(52), dp(36)).apply { marginStart = dp(8) })
        addView(actionRow, LayoutParams(LayoutParams.MATCH_PARENT, dp(36)).apply { topMargin = dp(6) })
        sessionsButton.visibility = GONE
    }

    // ------------------------------------------------------- G27 tab views

    /** Tab tap: a zero-count tab never switches; the strip just re-renders. */
    private fun onTabTap(tab: RailTab) {
        tabState.tap(tab, boundAgents.total, boundTasks.total)
        refreshTabs()
    }

    /**
     * Strip + row content for the open tab (every bind and every tap). F7:
     * tab colours/descriptions are diffed (identical tabs write nothing) and
     * only the OPEN tab's rows are rebound — counts and selection for every
     * tab are retained in [tabState]/[boundAgents]/[boundTasks] either way.
     */
    private fun refreshTabs() {
        val m = railTabs(tabState.open, boundAgents.total, boundTasks.total)
        for (tv in tabViews) {
            val t = m.tab(tv.tab)
            if (tv.boundLabel != t.label) {
                tv.boundLabel = t.label
                Theme.setText(tv.label, t.label)
            }
            val color = when {
                t.selected -> Theme.TEXT
                t.enabled -> Theme.TEXT2
                else -> Theme.TAB_DISABLED
            }
            if (tv.boundColor != color) {
                tv.boundColor = color
                tv.label.setTextColor(color)
            }
            if (tv.boundUnderline != t.selected) {
                tv.boundUnderline = t.selected
                tv.underline.visibility = if (t.selected) VISIBLE else INVISIBLE
            }
            val pill = t.pillText
            if (tv.boundPill != pill) {
                tv.boundPill = pill
                if (pill == null) {
                    tv.pill.visibility = GONE
                } else {
                    tv.pill.visibility = VISIBLE
                    Theme.setText(tv.pill, pill)
                }
            }
            if (tv.boundDesc != t.contentDescription) {
                tv.boundDesc = t.contentDescription
                tv.cell.contentDescription = t.contentDescription
            }
            if (tv.boundEnabled != t.enabled) {
                tv.boundEnabled = t.enabled
                tv.cell.isEnabled = t.enabled
            }
        }
        val open = tabState.open
        if (boundOpenTab != open) {
            boundOpenTab = open
            detailsWrap.visibility = if (open == RailTab.DETAILS) VISIBLE else GONE
            agentsWrap.visibility = if (open == RailTab.AGENTS) VISIBLE else GONE
            tasksWrap.visibility = if (open == RailTab.TASKS) VISIBLE else GONE
        }
        // F7: row contents only for the open tab (hidden rows rebind on open).
        when (open) {
            RailTab.AGENTS -> bindRows(agentSlots, agentsOverflow, boundAgents)
            RailTab.TASKS -> bindRows(taskSlots, tasksOverflow, boundTasks)
            RailTab.DETAILS -> Unit
        }
    }

    /** F7: an identical row model writes nothing (per-slot diff). */
    private fun bindRows(slots: List<BgRowViews>, overflow: TextView, m: BgRowsModel) {
        for (i in slots.indices) {
            val v = slots[i]
            val row = m.rows.getOrNull(i)
            if (row == null) {
                if (v.root.visibility != GONE) v.root.visibility = GONE
                v.bound = null
                continue
            }
            if (v.root.visibility != VISIBLE) v.root.visibility = VISIBLE
            if (v.bound == row) continue
            v.bound = row
            Theme.setText(v.title, row.title)
            if (row.model.isNullOrBlank()) {
                if (v.model.visibility != GONE) v.model.visibility = GONE
            } else {
                if (v.model.visibility != VISIBLE) v.model.visibility = VISIBLE
                Theme.setText(v.model, row.model.orEmpty())
            }
            Theme.setText(v.time, row.timeText)
            if (v.time.currentTextColor != row.timeColor) v.time.setTextColor(row.timeColor)
        }
        if (m.overflow == null) {
            if (overflow.visibility != GONE) overflow.visibility = GONE
        } else {
            if (overflow.visibility != VISIBLE) overflow.visibility = VISIBLE
            Theme.setText(overflow, m.overflow)
        }
    }

    /** Details | Agents | Tasks: labels + count pills + underlines. */
    private fun buildTabStrip() {
        tabStrip.addView(
            View(context).apply { setBackgroundColor(Theme.PANEL_TOP_RULE) },
            FrameLayout.LayoutParams(LayoutParams.MATCH_PARENT, dp(1), Gravity.BOTTOM),
        )
        val row = LinearLayout(context).apply { orientation = HORIZONTAL }
        for (tab in RailTab.entries) {
            val label = TextView(context).apply {
                setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11f)
                maxLines = 1
                includeFontPadding = false
                typeface = Type.w500()
            }
            val pill = TextView(context).apply {
                setTextSize(TypedValue.COMPLEX_UNIT_DIP, 10f)
                setTextColor(Theme.BG)
                gravity = Gravity.CENTER
                includeFontPadding = false
                typeface = Type.w500()
                fontFeatureSettings = "tnum"
                minWidth = dp(15)
                setPadding(dp(4), 0, dp(4), 0)
                background = GradientDrawable().apply {
                    cornerRadius = dp(8).toFloat()
                    setColor(Theme.ORANGE)
                }
            }
            val underline = View(context).apply {
                setBackgroundColor(Theme.ORANGE)
                visibility = INVISIBLE
            }
            val inner = LinearLayout(context).apply {
                orientation = HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                addView(label, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
                addView(pill, LayoutParams(LayoutParams.WRAP_CONTENT, dp(15)).apply {
                    marginStart = dp(5)
                })
            }
            // Content-sized cell (vertical LinearLayout): a MATCH_PARENT-width
            // child in a WRAP_CONTENT FrameLayout measured at the full strip
            // width and pushed Agents/Tasks out. In a vertical LinearLayout the
            // MATCH_PARENT underline contributes only its margins to the wrap
            // width (matchWidthLocally), so the cell wraps to inner and the
            // underline stretches to exactly that width (forceUniformWidth).
            val cell = LinearLayout(context).apply {
                orientation = VERTICAL
                addView(inner, LayoutParams(LayoutParams.WRAP_CONTENT, dp(22)))
                addView(underline, LayoutParams(LayoutParams.MATCH_PARENT, dp(2)))
                setOnClickListener { onTabTap(tab) }
            }
            tabViews.add(TabViews(tab, cell, label, pill, underline))
            row.addView(cell, LayoutParams(LayoutParams.WRAP_CONTENT, dp(24)).apply {
                if (tab != RailTab.DETAILS) marginStart = dp(14)
            })
        }
        tabStrip.addView(row, FrameLayout.LayoutParams(LayoutParams.MATCH_PARENT, dp(24)))
    }

    /** 4 fixed row slots + the "+N more running" line (no per-tick churn). */
    private fun buildBgRows(container: LinearLayout, slots: ArrayList<BgRowViews>, overflow: TextView) {
        for (i in 0 until MAX_BG_ROWS) {
            val v = bgRowViews()
            slots.add(v)
            container.addView(v.root, LayoutParams(LayoutParams.MATCH_PARENT, dp(26)).apply {
                bottomMargin = dp(4)
            })
        }
        overflow.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 10.5f)
        overflow.setTextColor(Theme.TEXT2)
        overflow.maxLines = 1
        overflow.includeFontPadding = false
        overflow.typeface = Type.w400()
        overflow.fontFeatureSettings = "tnum"
        overflow.setPadding(dp(2), 0, 0, 0)
        container.addView(overflow, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
    }

    /** One row (panel-v51): dot + title + optional model + right time. */
    private fun bgRowViews(): BgRowViews {
        val dotBox = FrameLayout(context).apply {
            // The glow ring overflows the 6 dp dot box (box-shadow in the design).
            clipChildren = false
            clipToPadding = false
            addView(
                View(context).apply {
                    background = GradientDrawable().apply {
                        shape = GradientDrawable.OVAL
                        setColor(android.graphics.Color.argb(38, 126, 226, 168)) // rgba(126,226,168,.15)
                    }
                },
                FrameLayout.LayoutParams(dp(12), dp(12), Gravity.CENTER),
            )
            addView(
                View(context).apply {
                    background = GradientDrawable().apply {
                        shape = GradientDrawable.OVAL
                        setColor(Theme.BG_DOT)
                    }
                },
                FrameLayout.LayoutParams(dp(6), dp(6), Gravity.CENTER),
            )
        }
        val title = TextView(context).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11.5f)
            setTextColor(Theme.TEXT)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            includeFontPadding = false
        }
        val model = TextView(context).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 10f)
            setTextColor(Theme.BG_MODEL)
            maxLines = 1
            includeFontPadding = false
            fontFeatureSettings = "tnum"
        }
        val time = TextView(context).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 10.5f)
            maxLines = 1
            includeFontPadding = false
            fontFeatureSettings = "tnum"
        }
        val root = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = GradientDrawable().apply {
                cornerRadius = dp(5).toFloat()
                setColor(Theme.BG_ROW)
                setStroke(dp(1), Theme.BG_ROW_BORDER)
            }
            setPadding(dp(8), 0, dp(8), 0)
            addView(dotBox, LayoutParams(dp(6), dp(6)))
            addView(title, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = dp(7)
            })
            addView(model, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                marginStart = dp(7)
            })
            addView(time, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                marginStart = dp(7)
            })
        }
        return BgRowViews(root, title, model, time)
    }

    /**
     * One stat cell: label over value, bottom divider #221C19 (G26). G26
     * clip-fix at 480 dpi (2-line title + 3-line activity is the ceiling):
     * the 5 0 4 padding is dropped so the natural label/value boxes fit the
     * weight-shrunk rows — digits and labels stay whole; only value descender
     * tails (the "ago" g) may kiss the divider in the worst case.
     * ponytail: zero padding is the ceiling; restore 5 0 4 if the header
     * ever gets shorter (drop the eyebrow or a status line).
     *
     * The label+value(+chips) block is centered between the rules that bound
     * the row. [topBandDp] is extra band above the cell box (row 0 reaches
     * up to the tab underline — the grid's topMargin): centering in that
     * taller band equals CENTER_VERTICAL with a matching bottom padding.
     */
    private fun statCell(labelText: String, topBandDp: Int = 0): LinearLayout {
        val label = TextView(context).apply {
            text = labelText
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 9f)
            setTextColor(Theme.TEXT3)
            letterSpacing = 0.06f
            maxLines = 1
            includeFontPadding = false
            typeface = Type.w400()
            fontFeatureSettings = "tnum"
        }
        statLabels.add(label)
        val value = TextView(context).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12f)
            setTextColor(Theme.TEXT)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            includeFontPadding = false
            typeface = Type.w400()
            fontFeatureSettings = "tnum"
        }
        statValues.add(value)
        val chips = ChipFlow(context)
        statChipFlows.add(chips)
        val inner = LinearLayout(context).apply {
            orientation = VERTICAL
            gravity = Gravity.CENTER_VERTICAL
            if (topBandDp > 0) setPadding(0, 0, 0, dp(topBandDp))
            addView(label, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
            addView(value, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(1)
            })
            addView(chips, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(1)
            })
        }
        return LinearLayout(context).apply {
            orientation = VERTICAL
            // No hardware layer here on purpose: the Turn/Last-active values
            // tick every second and a changing text re-records + re-uploads its
            // layer FBO (the measured "Slow bitmap uploads" spikes). Un-layered
            // ticking text is one glyph-run redraw.
            addView(inner, LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f))
            addView(
                View(context).apply { setBackgroundColor(Theme.PANEL_ROW_DIVIDER) },
                LayoutParams(LayoutParams.MATCH_PARENT, dp(1)),
            )
        }
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        super.onMeasure(
            MeasureSpec.makeMeasureSpec(dp(RAIL_WIDTH_DP), MeasureSpec.EXACTLY),
            heightMeasureSpec,
        )
    }

    private fun dp(v: Int): Int = Theme.dp(v, this)

    private companion object {
        const val RAIL_WIDTH_DP = 214
    }
}


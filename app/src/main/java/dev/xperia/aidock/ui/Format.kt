package dev.xperia.aidock.ui

import dev.xperia.aidock.data.SessionState
import java.time.Duration
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException
import kotlin.math.abs
import kotlin.math.roundToLong

/**
 * Pure formatting helpers (JVM-testable, no Android imports).
 * Countdown labels render at displayed precision; callers tick at 1 s.
 */
object Format {

    /**
     * Perf: the same handful of per-session RFC 3339 strings are re-parsed on
     * every 1 Hz rebind and `Instant.parse` dominates the bind cost on the
     * dock. Bounded memo — wholesale-cleared past [PARSE_CACHE_MAX] so per-
     * session churn can't grow it. Misses (null) are never cached.
     */
    private val parseCache = java.util.concurrent.ConcurrentHashMap<String, Long>(64)
    private const val PARSE_CACHE_MAX = 512

    /** RFC3339 UTC (Z or offset) → epoch ms; null/unparseable → null. */
    fun parseRfc3339(s: String?): Long? {
        if (s.isNullOrEmpty()) return null
        parseCache[s]?.let { return it }
        val parsed = try {
            Instant.parse(s).toEpochMilli()
        } catch (_: DateTimeParseException) {
            try {
                OffsetDateTime.parse(s).toInstant().toEpochMilli()
            } catch (_: DateTimeParseException) {
                null
            }
        }
        if (parsed != null) {
            if (parseCache.size >= PARSE_CACHE_MAX) parseCache.clear()
            parseCache[s] = parsed
        }
        return parsed
    }

    // ------------------------------------------------ F11 display boundaries
    // ms until the rendered label's text would next change (tick scheduling);
    // the tick sleeps to the earliest boundary instead of waking every second.

    /**
     * [ago] boundary: "just now" (< 60 s) flips at 60 s, "Nm ago" at minute
     * marks of the age, "Nh ago" at hour marks, "Nd ago" at day marks.
     * Past boundary (negative age) clamps to age 0 and returns 60 s — at
     * least one normal tick step (>= [SessionPresentation.MIN_TICK_MS]),
     * never 0/1. The caller clamps the composed delay anyway. Labels are
     * unaffected.
     */
    fun agoChangeMs(ageMs: Long): Long {
        val a = ageMs.coerceAtLeast(0L)
        return when {
            a < 60_000L -> 60_000L - a
            a < 3_600_000L -> 60_000L - a % 60_000L
            a < 86_400_000L -> 3_600_000L - a % 3_600_000L
            else -> 86_400_000L - a % 86_400_000L
        }
    }

    /**
     * Countdown boundary of [remainingMs] at displayed precision ("2d 4h"
     * hour marks / "1h 23m" minute marks / second marks below an hour) plus
     * the expiry instant itself (the flip to "now"/"reset").
     * Past/expired boundary ([remainingMs] <= 0) returns 1 s — at least one
     * normal tick step (>= [SessionPresentation.MIN_TICK_MS]), never 0/1.
     * The caller clamps the composed delay anyway. Labels are unaffected.
     */
    fun countdownChangeMs(remainingMs: Long): Long {
        if (remainingMs <= 0) return 1_000L
        val step = when {
            remainingMs >= 86_400_000L -> 3_600_000L
            remainingMs >= 3_600_000L -> 60_000L
            else -> 1_000L
        }
        val toBoundary = remainingMs % step
        return minOf(remainingMs, if (toBoundary == 0L) step else toBoundary)
    }

    /**
     * [compactDuration] boundary: second marks below an hour, minute marks above.
     * Past boundary (negative elapsed) clamps to 0 and returns 1 s — at
     * least one normal tick step (>= [SessionPresentation.MIN_TICK_MS]),
     * never 0/1. The caller clamps the composed delay anyway. Labels are
     * unaffected.
     */
    fun compactDurationChangeMs(elapsedMs: Long): Long {
        val e = elapsedMs.coerceAtLeast(0L)
        return if (e < 3_600_000L) 1_000L - e % 1_000L else 60_000L - e % 60_000L
    }

    /**
     * [compactRemaining] boundary: minute marks plus the expiry instant.
     * Past/expired boundary ([remainingMs] <= 0) returns 1 s — at least one
     * normal tick step (>= [SessionPresentation.MIN_TICK_MS]), never 0/1.
     * The caller clamps the composed delay anyway. Labels are unaffected.
     */
    fun compactRemainingChangeMs(remainingMs: Long): Long {
        if (remainingMs <= 0) return 1_000L
        val toBoundary = remainingMs % 60_000L
        return minOf(remainingMs, if (toBoundary == 0L) 60_000L else toBoundary)
    }

    private val hhmmPattern: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm")

    /** Wall-clock "HH:mm" of [epochMs] in [zone]; defaults to the device's zone. */
    fun hhmm(epochMs: Long, zone: ZoneId = ZoneId.systemDefault()): String =
        hhmmPattern.withZone(zone).format(Instant.ofEpochMilli(epochMs))

    /**
     * Countdown to [targetMs] from [nowMs] at displayed precision:
     * "2d 4h" / "1h 23m" / "4m 12s" / "45s" / "now" / "—" (unknown).
     */
    fun countdown(targetMs: Long?, nowMs: Long): String {
        if (targetMs == null) return "—"
        val remaining = targetMs - nowMs
        if (remaining <= 0) return I18n.t.now
        val d = Duration.ofMillis(remaining)
        val days = d.toDays()
        val hours = d.toHoursPart()
        val minutes = d.toMinutesPart()
        val seconds = d.toSecondsPart()
        return when {
            days > 0 -> if (hours > 0) "${days}d ${hours}h" else "${days}d"
            d.toHours() > 0 -> if (minutes > 0) "${hours}h ${minutes}m" else "${hours}h"
            d.toMinutes() > 0 -> if (seconds > 0) "${minutes}m ${seconds}s" else "${minutes}m"
            else -> "${seconds}s"
        }
    }

    /**
     * Compact hour+minute label: "4h38m" / "111h35m", or "1h" when there are
     * no minutes. G5 deliberate deviation from the ui-spec example formats
     * ("4h 38m"): the tile's project name must fit at 13.5sp beside the ago
     * string, and the space between the parts costs ~3 dp of title width.
     */
    /**
     * Compact age "33h25m" (G5): "33h25m" under 100 h. 3-digit-hour minutes
     * are noise and break the fixed tile box, so "116h4m" renders "116h".
     */
    fun hm(hours: Long, minutes: Long): String =
        if (hours >= 100) "${hours}h"
        else if (minutes > 0) "${hours}h${minutes}m"
        else "${hours}h"

    /** Compact token count: 999 / 12.4k / 1.8M / 2.1B. */
    fun tokens(n: Long): String = when {
        abs(n) < 1_000 -> n.toString()
        abs(n) < 1_000_000 -> trim1(n / 1_000.0) + "k"
        abs(n) < 1_000_000_000 -> trim1(n / 1_000_000.0) + "M"
        else -> trim1(n / 1_000_000_000.0) + "B"
    }

    private fun trim1(v: Double): String {
        val r = (v * 10).roundToLong() / 10.0
        return if (r == r.toLong().toDouble()) r.toLong().toString() else r.toString()
    }

    /** costUsd null = unpriced → "—", never "$0.00". */
    fun cost(usd: Double?): String =
        if (usd == null) "—" else "$" + trim2(usd)

    private fun trim2(v: Double): String {
        val r = (v * 100).roundToLong() / 100.0
        return String.format(java.util.Locale.US, "%.2f", r)
    }

    /** Percent with no trailing ".0": 62.5→"62.5%", 41→"41%". */
    fun percent(p: Double): String {
        val r = (p * 10).roundToLong() / 10.0
        return if (r == r.toLong().toDouble()) "${r.toLong()}%" else "$r%"
    }

    /** Relative "last activity" label: "just now" / "4m ago" / "3h ago" / "2d ago". */
    fun ago(tsMs: Long?, nowMs: Long): String {
        if (tsMs == null) return "—"
        val delta = nowMs - tsMs
        if (delta < 60_000) return I18n.t.justNow
        val d = Duration.ofMillis(abs(delta))
        val label = when {
            d.toDays() > 0 -> "${d.toDays()}d"
            d.toHours() > 0 -> "${d.toHours()}h"
            else -> "${d.toMinutes()}m"
        }
        return if (delta >= 0) I18n.t.ago(label) else I18n.t.inTime(label)
    }

    /**
     * G27 background elapsed: "2h 02m" (>= 1 h: H + zero-padded minutes),
     * "1m 12s" (< 1 h: M + zero-padded seconds), "40s" (< 1 m). Ticks at 1 s.
     */
    fun compactDuration(seconds: Long): String {
        val s = seconds.coerceAtLeast(0L)
        return when {
            s < 60 -> "${s}s"
            s < 3600 -> "${s / 60}m ${pad2(s % 60)}s"
            else -> "${s / 3600}h ${pad2((s % 3600) / 60)}m"
        }
    }

    /**
     * G27 monitor expiry ("stops in 27m"): minute granularity —
     * "1h 02m" / "27m" / "0m". A sub-minute remainder reads "0m" (the wire
     * drops the monitor at expiry; until then the row just says 0m).
     */
    fun compactRemaining(seconds: Long): String {
        val m = seconds.coerceAtLeast(0L) / 60
        return if (m >= 60) "${m / 60}h ${pad2(m % 60)}m" else "${m}m"
    }

    private fun pad2(v: Long): String = if (v < 10) "0$v" else v.toString()

    /** Badge for a session state — largest text after plan %. */
    fun sessionBadge(s: SessionState): Badge = when (s) {
        SessionState.WORKING -> Badge("WORKING", Tone.ACTIVE)
        SessionState.WAITING -> Badge("WAITING", Tone.WARN)
        SessionState.BACKGROUND -> Badge("BACKGROUND", Tone.ACTIVE)
        SessionState.IDLE -> Badge("IDLE", Tone.IDLE)
        SessionState.DONE -> Badge("DONE", Tone.DONE)
    }

    enum class Tone { ACTIVE, WARN, IDLE, DONE, ERR, PLAIN }

    data class Badge(val label: String, val tone: Tone)
}

package dev.xperia.aidock

import dev.xperia.aidock.data.LimitKind
import dev.xperia.aidock.data.LimitWindow
import dev.xperia.aidock.data.SnapshotParser
import dev.xperia.aidock.ui.AppIcon
import dev.xperia.aidock.ui.LimitsDisplay
import dev.xperia.aidock.ui.LimitsReason
import dev.xperia.aidock.ui.SessionPresentation
import dev.xperia.aidock.ui.appIconFor
import dev.xperia.aidock.ui.asOfText
import dev.xperia.aidock.ui.barGroup
import dev.xperia.aidock.ui.barGroupText
import dev.xperia.aidock.ui.barItem
import dev.xperia.aidock.ui.barItemText
import dev.xperia.aidock.ui.barLineText
import dev.xperia.aidock.ui.barTalkLabel
import dev.xperia.aidock.ui.barValueColor
import dev.xperia.aidock.ui.claudeSparkPoints
import dev.xperia.aidock.ui.costAmt
import dev.xperia.aidock.ui.costLine
import dev.xperia.aidock.ui.displayLimits
import dev.xperia.aidock.ui.limitLabel
import dev.xperia.aidock.ui.limitsReason
import dev.xperia.aidock.ui.limitsReasonText
import dev.xperia.aidock.ui.limitsRow
import dev.xperia.aidock.ui.limitCountdown
import dev.xperia.aidock.ui.limitsStatus
import dev.xperia.aidock.ui.limitsVisible
import dev.xperia.aidock.ui.providerLimitsStatus
import dev.xperia.aidock.ui.resetsCell
import dev.xperia.aidock.ui.retryMinutesText
import dev.xperia.aidock.ui.toggleLimits
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset

class LimitsOutlookTest {

    // 2027-01-15T12:26:00Z = 19:26 in Asia/Ho_Chi_Minh; now+2h14m resets at "21:40" local.
    private val nowMs = Instant.parse("2027-01-15T12:26:00Z").toEpochMilli()
    private val zone: ZoneId = ZoneId.of("Asia/Ho_Chi_Minh")

    private fun iso(deltaMs: Long): String = Instant.ofEpochMilli(nowMs + deltaMs).toString()

    private fun lim(
        label: String,
        used: Double,
        resetsAt: String? = null,
        elapsed: Double? = null,
        windowSeconds: Double? = null,
        kind: LimitKind = LimitKind.FIVE_HOUR,
    ) = LimitWindow(
        kind = kind,
        usedPercent = used,
        resetsAt = resetsAt,
        label = label,
        windowSeconds = windowSeconds,
        elapsedPercent = elapsed,
    )

    // ------------------------------------------------------------- bar text

    @Test
    fun barLineMatchesSpecExample() {
        val claude = barGroup(
            "Claude",
            listOf(
                lim("5-hour", 34.0, resetsAt = iso(2 * 3600_000L + 14 * 60_000L)),
                lim("Weekly", 52.0, resetsAt = iso(3 * 86400_000L + 4 * 3600_000L), kind = LimitKind.WEEKLY),
                lim("Fable", 9.0, kind = LimitKind.MODEL_WEEKLY),
            ),
            nowMs,
        )
        val codex = barGroup(
            "Codex",
            listOf(
                lim("5h", 12.0, resetsAt = iso(3 * 3600_000L + 28 * 60_000L)),
                lim("7d", 92.0, resetsAt = iso(2 * 86400_000L + 3 * 3600_000L), kind = LimitKind.WEEKLY),
            ),
            nowMs,
        )
        assertEquals(
            "5h 34% 2h 14m  Week 52% 3d 4h  |  5h 12% 3h 28m  Week 92% 2d 3h",
            barLineText(listOf(claude, codex)),
        )
    }

    @Test
    fun barItemRedExactlyNinetyNotEightyNinePointNine() {
        assertTrue(barItem(lim("5h", 90.0), nowMs).red)
        assertFalse(barItem(lim("5h", 89.9), nowMs).red)
    }

    @Test
    fun barUnavailableFallback() {
        assertEquals("limits unavailable", barGroupText(barGroup("Claude", emptyList(), nowMs)))
    }

    // --------------------------------------------------- G21 wire labels

    @Test
    fun labelsMapFromKindNotWireLabel() {
        assertEquals("5h", limitLabel(LimitKind.FIVE_HOUR))
        assertEquals("Week", limitLabel(LimitKind.WEEKLY))
        // wire labels "5h"/"7d"/"5-hour"/"Weekly" are ignored — kind decides
        assertEquals("5h", barItem(lim("5-hour", 34.0, iso(3600_000L)), nowMs).key)
        assertEquals("5h", barItem(lim("7d", 34.0, iso(3600_000L)), nowMs).key)
        assertEquals("Week", barItem(lim("Weekly", 52.0, iso(3600_000L), kind = LimitKind.WEEKLY), nowMs).key)
        assertEquals("Week", barItem(lim("5h", 52.0, iso(3600_000L), kind = LimitKind.WEEKLY), nowMs).key)
        assertEquals("5h", limitsRow(lim("5-hour", 34.0, iso(3600_000L)), nowMs, zone).limit)
        assertEquals("Week", limitsRow(lim("7d", 52.0, iso(3600_000L), kind = LimitKind.WEEKLY), nowMs, zone).limit)
    }

    @Test
    fun modelWeeklyWindowsAreNeverRendered() {
        val limits = listOf(
            lim("5-hour", 34.0, iso(3600_000L)),
            lim("Weekly", 52.0, iso(3600_000L), kind = LimitKind.WEEKLY),
            lim("Fable", 9.0, kind = LimitKind.MODEL_WEEKLY),
        )
        // one choke point drops Fable for both the bar and the view table
        assertEquals(2, displayLimits(limits).size)
        assertEquals(listOf("5h", "Week"), displayLimits(limits).map { limitLabel(it.kind) })
        val g = barGroup("Claude", limits, nowMs)
        assertEquals(listOf("5h", "Week"), g.items.map { it.key })
        assertFalse(barLineText(listOf(g)).contains("Fable"))
        assertEquals(2, displayLimits(limits).map { limitsRow(it, nowMs, zone) }.size)
    }

    // ------------------------------------------- C4 reason + retry formatting

    @Test
    fun barReasonMapsErrorKind() {
        assertEquals(LimitsReason.RATE_LIMITED, limitsReason("rate_limited", null))
        assertEquals(LimitsReason.NETWORK, limitsReason("network", null))
        assertEquals(LimitsReason.UNAVAILABLE, limitsReason("unknown", null))
        assertEquals(LimitsReason.UNAVAILABLE, limitsReason("sign_in_expired", null))
        assertEquals("rate limited, retry 4m", limitsReasonText(limitsReason("rate_limited", null), 240L))
        assertEquals("rate limited", limitsReasonText(limitsReason("rate_limited", null)))
        assertEquals("network error", limitsReasonText(limitsReason("network", null)))
        assertEquals("limits unavailable", limitsReasonText(limitsReason("unknown", null)))
        // errorKind "unknown" + text -> the text, verbatim
        val text = "No Claude turn yet – limits appear after the next reply"
        assertEquals(text, limitsReasonText(limitsReason("unknown", text), null, text))
    }

    @Test
    fun barReasonFallsBackToErrorTextKeywords() {
        assertEquals(LimitsReason.RATE_LIMITED, limitsReason(null, "HTTP 429 from the usage API"))
        assertEquals(LimitsReason.RATE_LIMITED, limitsReason(null, "rate limit exceeded"))
        assertEquals(LimitsReason.NETWORK, limitsReason(null, "timeout contacting the usage API"))
        assertEquals(LimitsReason.NETWORK, limitsReason(null, "connection refused"))
        assertEquals(LimitsReason.UNAVAILABLE, limitsReason(null, "not logged in"))
        assertEquals(LimitsReason.UNAVAILABLE, limitsReason(null, null))
        // G21: the "expired ->" inference is gone; a generic text renders as-is
        val expired = "credential expired - open Claude Code to refresh"
        assertEquals(LimitsReason.UNAVAILABLE, limitsReason(null, expired))
        assertEquals(expired, limitsReasonText(limitsReason(null, expired), null, expired))
        assertEquals("not logged in", limitsReasonText(limitsReason(null, "not logged in"), null, "not logged in"))
    }

    @Test
    fun renderedReasonsNeverContainSignIn() {
        val kinds = listOf(null, "unknown", "rate_limited", "network", "sign_in_expired")
        val errors = listOf(
            null,
            "credential expired - open Claude Code to refresh",
            "Expired OAuth token",
            "No Claude turn yet – limits appear after the next reply",
            "Install the dock-limits mod",
            "HTTP 500",
        )
        for (k in kinds) {
            for (e in errors) {
                val rendered = limitsReasonText(limitsReason(k, e), 240L, e)
                assertFalse("kind=$k error=$e -> $rendered", rendered.contains("sign-in"))
            }
        }
    }

    @Test
    fun retryMinutesRoundedToMinutes() {
        assertEquals("4m", retryMinutesText(240L))
        assertEquals("3m", retryMinutesText(150L))
        assertEquals("2m", retryMinutesText(90L))
        assertEquals("1m", retryMinutesText(30L))
        assertEquals("1m", retryMinutesText(2L))
        assertEquals("1m", retryMinutesText(0L))
    }

    // ------------------------------------- end-to-end wire -> provider -> bar

    private fun barFromWire(freshnessJson: String): String {
        val json = """
            {"schemaVersion":1,"streamId":"x","revision":1,"observedAt":"2027-01-15T12:26:00Z",
             "providers":[{"id":"claude","displayName":"Claude","logoKey":"l","petKey":"k","state":"ok",
               "sources":[{"id":"usage_api","label":"Usage API","freshness":$freshnessJson}],
               "limits":[]}]}
        """.trimIndent()
        val p = SnapshotParser.parseSnapshot(json).providers[0]
        return barGroupText(barGroup(p.displayName, p.limits, nowMs, providerLimitsStatus(p, nowMs)))
    }

    @Test
    fun barReasonPerErrorKindEndToEnd() {
        assertEquals(
            "rate limited, retry 4m",
            barFromWire("""{"stale":true,"error":"rate limited","errorKind":"rate_limited","retryAfterSeconds":240}"""),
        )
        assertEquals(
            "rate limited",
            barFromWire("""{"stale":true,"error":"rate limited","errorKind":"rate_limited","retryAfterSeconds":null}"""),
        )
        assertEquals(
            "network error",
            barFromWire("""{"stale":true,"error":"connection refused","errorKind":"network","retryAfterSeconds":null}"""),
        )
        // unknown + text -> the text; unknown without text -> "limits unavailable"
        assertEquals(
            "HTTP 500",
            barFromWire("""{"stale":true,"error":"HTTP 500","errorKind":"unknown","retryAfterSeconds":null}"""),
        )
        assertEquals(
            "limits unavailable",
            barFromWire("""{"stale":true,"errorKind":"unknown","retryAfterSeconds":null}"""),
        )
    }

    @Test
    fun unknownErrorKindRendersWireTextVerbatim() {
        assertEquals(
            "No Claude turn yet – limits appear after the next reply",
            barFromWire(
                """{"stale":true,"error":"No Claude turn yet – limits appear after the next reply","errorKind":"unknown"}""",
            ),
        )
        assertEquals(
            "Install the dock-limits mod",
            barFromWire("""{"stale":true,"error":"Install the dock-limits mod","errorKind":"unknown"}"""),
        )
    }

    @Test
    fun barReasonTextInferenceOnlyWhenErrorKindAbsent() {
        assertEquals(
            "rate limited, retry 3m",
            barFromWire("""{"stale":true,"error":"HTTP 429 from the usage API","retryAfterSeconds":150}"""),
        )
        assertEquals(
            "network error",
            barFromWire("""{"stale":true,"error":"timeout contacting the usage API"}"""),
        )
    }

    @Test
    fun barUnavailableShowsReasonNotBare() {
        val status = limitsStatus(
            hasLimits = false,
            nowMs = nowMs,
            errorKind = "unknown",
            error = "Install the dock-limits mod",
        )
        assertEquals("Install the dock-limits mod", barGroupText(barGroup("Claude", emptyList(), nowMs, status)))
        val rate = limitsStatus(
            hasLimits = false,
            nowMs = nowMs,
            errorKind = "rate_limited",
            retryAfterSeconds = 240L,
        )
        assertEquals("rate limited, retry 4m", barGroupText(barGroup("Claude", emptyList(), nowMs, rate)))
    }

    // ------------------------------------------------------- G21 reset rules

    @Test
    fun pastResetRendersZeroAndResetNote() {
        val l = lim("5-hour", 92.0, iso(-60_000L))
        val item = barItem(l, nowMs)
        assertEquals("5h", item.key)
        assertEquals("0%", item.value)
        assertEquals("reset", item.countdown)
        assertFalse(item.red)
        assertEquals("5h 0% reset", barItemText(item))

        val row = limitsRow(l, nowMs, zone)
        assertEquals("0%", row.used)
        assertFalse(row.usedRed)
        assertEquals("reset", row.resets)
        assertFalse("no future reset time invented", row.resets.contains(":"))

        // a reset exactly now is already past
        assertEquals("reset", barItem(lim("5h", 50.0, iso(0)), nowMs).countdown)
        assertEquals("0%", limitsRow(lim("5h", 50.0, iso(0)), nowMs, zone).used)
        // future resets keep the countdown
        assertEquals("2h", barItem(lim("5h", 50.0, iso(2 * 3600_000L)), nowMs).countdown)
    }

    // ------------------------- R9: expired window keeps the reset note on wire

    @Test
    fun expiredWindowFromWireJsonRendersResetNotDash() {
        // Exact wire JSON generated by Python wire_limits from the real Codex
        // shape (resets_at = numeric epoch in the past). R9 keeps the elapsed
        // resetsAt, so this renders "reset" -- never a dash, never a new reset.
        val expired = """{"kind": "five_hour", "usedPercent": 0.0, "resetsAt": "2027-01-15T10:26:00Z", "label": "5-hour", "windowSeconds": 18000, "elapsedPercent": 100.0}"""
        val unknown = """{"kind": "five_hour", "usedPercent": 9.0, "resetsAt": null, "label": "5-hour", "windowSeconds": null, "elapsedPercent": null}"""

        fun windowOf(limitsJson: String): LimitWindow = SnapshotParser.parseSnapshot(
            """
            {"schemaVersion":1,"streamId":"x","revision":1,"observedAt":"2027-01-15T12:26:00Z",
             "providers":[{"id":"codex","displayName":"Codex","logoKey":"l","petKey":"k","state":"ok",
               "sources":[],"limits":[$limitsJson]}]}
            """.trimIndent(),
        ).providers[0].limits[0]

        val past = windowOf(expired)
        assertEquals("reset", limitsRow(past, nowMs, zone).resets)
        assertEquals("reset", barItem(past, nowMs).countdown)
        assertEquals("0%", limitsRow(past, nowMs, zone).used)

        // unknown reset (resetsAt null) still renders the dash -- no invented reset
        val none = windowOf(unknown)
        assertEquals("—", limitsRow(none, nowMs, zone).resets)
        assertNull(barItem(none, nowMs).countdown)
    }

    // ------------------------------------------------- G21 "as of HH:MM"

    @Test
    fun barAsOfOnlyWhenDataOlderThan30Min() {
        val limits = listOf(lim("5h", 34.0, resetsAt = iso(2 * 3600_000L)))
        val fresh = limitsStatus(
            hasLimits = true,
            nowMs = nowMs,
            error = "timeout contacting the usage API",
            stale = true,
            lastSuccessAtMs = nowMs - 10 * 60_000L,
        )
        assertEquals(LimitsDisplay.LAST_GOOD, fresh.display)
        val gFresh = barGroup("Claude", limits, nowMs, fresh, zone)
        assertFalse(gFresh.unavailable)
        assertTrue(gFresh.dimmed)
        assertNull("fresh-but-failed never shows 'as of'", gFresh.asOfText)
        assertEquals("5h 34% 2h", barGroupText(gFresh))

        // exactly 30 min: not OLDER than 30 min -> no marker; values kept
        val at30 = limitsStatus(
            hasLimits = true,
            nowMs = nowMs,
            error = "timeout contacting the usage API",
            stale = true,
            lastSuccessAtMs = nowMs - 30 * 60_000L,
        )
        assertNull(barGroup("Claude", limits, nowMs, at30, zone).asOfText)

        val at31 = limitsStatus(
            hasLimits = true,
            nowMs = nowMs,
            error = "timeout contacting the usage API",
            stale = true,
            lastSuccessAtMs = nowMs - 31 * 60_000L,
        )
        val g31 = barGroup("Claude", limits, nowMs, at31, zone)
        assertEquals("as of 18:55", g31.asOfText)
        assertEquals("5h 34% 2h  as of 18:55", barGroupText(g31))

        val at40 = limitsStatus(
            hasLimits = true,
            nowMs = nowMs,
            error = "timeout contacting the usage API",
            stale = true,
            lastSuccessAtMs = nowMs - 40 * 60_000L,
        )
        val g40 = barGroup("Claude", limits, nowMs, at40, zone)
        assertFalse("stale failed data keeps its values", g40.unavailable)
        assertEquals(1, g40.items.size)
        assertEquals("as of 18:46", g40.asOfText)
    }

    @Test
    fun viewAlwaysShowsAsOfWhenTimestampKnown() {
        // the view shows the age marker at ANY age — including fresh data
        assertEquals("as of 19:16", asOfText(nowMs - 10 * 60_000L, zone))
        assertEquals("as of 18:46", asOfText(nowMs - 40 * 60_000L, zone))
        assertEquals("as of 12:16", asOfText(nowMs - 10 * 60_000L, ZoneOffset.UTC))
        assertNull(asOfText(null, zone))
    }

    @Test
    fun freshLimitsAreOkAndFailedWithoutValuesIsUnavailable() {
        val ok = limitsStatus(
            hasLimits = true,
            nowMs = nowMs,
            lastSuccessAtMs = nowMs - 30_000L,
        )
        assertEquals(LimitsDisplay.OK, ok.display)
        val never = limitsStatus(
            hasLimits = false,
            nowMs = nowMs,
            error = "No Claude turn yet – limits appear after the next reply",
            errorKind = "unknown",
            stale = true,
            lastSuccessAtMs = null,
        )
        assertEquals(LimitsDisplay.UNAVAILABLE, never.display)
        assertEquals(LimitsReason.UNAVAILABLE, never.reason)
    }

    @Test
    fun viewNoteRendersWireErrorVerbatim() {
        val text = "No Claude turn yet – limits appear after the next reply"
        assertEquals(text, limitsReasonText(limitsReason("unknown", text), null, text))
        assertEquals("limits unavailable", limitsReasonText(limitsReason("unknown", null), null, null))
        assertEquals("limits unavailable", limitsReasonText(limitsReason("unknown", null), null, "  "))
    }

    @Test
    fun barCountdownFormats() {
        val g = barGroup(
            "Claude",
            listOf(
                lim("5-hour", 34.0, resetsAt = iso(2 * 3600_000L + 14 * 60_000L)),
                lim("Weekly", 52.0, resetsAt = iso(3 * 86400_000L + 4 * 3600_000L), kind = LimitKind.WEEKLY),
                lim("5h", 9.0),
            ),
            nowMs,
        )
        assertEquals("2h 14m", g.items[0].countdown)
        assertEquals("3d 4h", g.items[1].countdown)
        assertEquals("5h 9%", barItemText(g.items[2]))
        assertEquals("5h 34% 2h 14m", barItemText(g.items[0]))
    }

    @Test
    fun limitCountdownPrecisionBuckets() {
        // Mirrors FormatTest.countdown* (Format.countdown is JVM-only: its
        // java.time Duration.toXxxPart calls crash on API 26 runtimes).
        assertEquals("—", limitCountdown(null, nowMs))
        assertEquals("reset", limitCountdown(nowMs - 1_000L, nowMs))
        assertEquals("reset", limitCountdown(nowMs, nowMs))
        assertEquals("45s", limitCountdown(nowMs + 45_000L, nowMs))
        assertEquals("4m 12s", limitCountdown(nowMs + 252_000L, nowMs))
        assertEquals("1h 23m", limitCountdown(nowMs + 5_000_000L, nowMs))
        assertEquals("2d 4h", limitCountdown(nowMs + 2 * 86_400_000L + 4 * 3_600_000L, nowMs))
        assertEquals("1m 1s", limitCountdown(nowMs + 61_000L, nowMs))
        assertEquals("1m", limitCountdown(nowMs + 60_000L, nowMs))
        assertEquals("59s", limitCountdown(nowMs + 59_000L, nowMs))
    }

    // ----------------------------------------------------------- table rows

    @Test
    fun tableRowCells() {
        val row = limitsRow(
            lim("5-hour", 34.0, iso(2 * 3600_000L + 14 * 60_000L), elapsed = 62.5, windowSeconds = 18000.0),
            nowMs,
            zone,
        )
        assertEquals("5h", row.limit)
        assertEquals("34%", row.used)
        assertFalse(row.usedRed)
        assertEquals("62.5%", row.window)
        assertEquals("21:40 · in 2h 14m", row.resets)
        assertEquals("Plenty left", row.outlook)
        assertFalse(row.outlookRed)
    }

    @Test
    fun tableRowUnknownWindowAndResetAreDashes() {
        val row = limitsRow(lim("5h", 9.0), nowMs, zone)
        assertEquals("—", row.window)
        assertEquals("—", row.resets)
        assertEquals("On pace", row.outlook)
    }

    @Test
    fun tableRowRedAtNinetyOnUsedAndOutlook() {
        val red = limitsRow(lim("Week", 90.0, iso(60_000L), elapsed = 50.0), nowMs, zone)
        assertTrue(red.usedRed)
        assertTrue(red.outlookRed)
        val plain = limitsRow(lim("Week", 89.9, iso(60_000L), elapsed = 50.0), nowMs, zone)
        assertFalse(plain.usedRed)
        assertFalse(plain.outlookRed)
    }

    @Test
    fun tableRowOutlookFullInProjection() {
        // T = (10000 * 0.25) * 50/50 = 2500s -> "Full in ~41m" (reset in 50m first)
        val row = limitsRow(
            lim("Week", 50.0, iso(50 * 60_000L), elapsed = 25.0, windowSeconds = 10000.0),
            nowMs,
            zone,
        )
        assertEquals("Full in ~41m", row.outlook)
        assertEquals("20:16 · in 50m", row.resets)
    }

    @Test
    fun outlookMatchesSessionPresentationProjection() {
        // T = (3600 * 0.8) * 5/95 = 151.6s -> "Full in ~2m" (reset in 5m first)
        val row = limitsRow(
            lim("5h", 95.0, iso(5 * 60_000L), elapsed = 80.0, windowSeconds = 3600.0),
            nowMs,
            zone,
        )
        assertEquals(SessionPresentation.outlook(95.0, 80.0, 3600.0, 300.0), row.outlook)
        assertEquals("Full in ~2m", row.outlook)
    }

    @Test
    fun resetsCellPastAndUnknown() {
        assertEquals("—", resetsCell(null, nowMs, zone))
        assertEquals("reset", resetsCell(nowMs, nowMs, zone))
        assertEquals("reset", resetsCell(nowMs - 1_000L, nowMs, ZoneOffset.UTC))
        assertEquals("21:40 · in 2h 14m", resetsCell(nowMs + 2 * 3600_000L + 14 * 60_000L, nowMs, zone))
    }

    // ------------------------------------------------------------- cost line

    @Test
    fun costLineFormatsThousandsWithCommas() {
        assertEquals("$156.11 today · $1,335.00 last 7 days", costLine(156.11, 1335.0))
        assertEquals("$1,234,567.00 today · $0.42 last 7 days", costLine(1234567.0, 0.42))
        assertEquals("— today · $12.00 last 7 days", costLine(null, 12.0))
    }

    @Test
    fun costAmtAlwaysTwoDecimals() {
        // B7: money always has 2 decimals — "$1.80" never "$1.8".
        assertEquals("$1.80", costAmt(1.8))
        assertEquals("$11.78", costAmt(11.78))
        assertEquals("$0.00", costAmt(0.0))
        assertEquals("$1,335.00", costAmt(1335.0))
        assertEquals("$156.11", costAmt(156.11))
        assertEquals("$1,335.50", costAmt(1335.5))
        assertEquals("—", costAmt(null))
    }

    // ------------------------------------------------- G18 bar app icons

    @Test
    fun barSegmentShowsIconNotAppNames() {
        assertEquals(AppIcon.SPARK, appIconFor("Claude"))
        assertEquals(AppIcon.PNG_LOGO, appIconFor("Codex"))
        val g = barGroup("Claude", listOf(lim("5h", 34.0)), nowMs)
        val text = barGroupText(g)
        assertFalse("icon replaces the name in visible text", text.contains("Claude"))
        assertFalse(text.contains("Codex"))
    }

    @Test
    fun barTalkBackLabelNamesBothApps() {
        assertEquals(
            "Claude and Codex plan limits, show limit details",
            barTalkLabel(listOf("Claude", "Codex"), inLimits = false),
        )
        assertEquals(
            "Claude and Codex plan limits, back to sessions",
            barTalkLabel(listOf("Claude", "Codex"), inLimits = true),
        )
    }

    @Test
    fun claudeSparkIsThe24PointStar() {
        val pts = claudeSparkPoints()
        assertEquals(24, pts.size)
        assertEquals(12f, pts[0].first, 0.01f)
        assertEquals(0.5f, pts[0].second, 0.01f)
        for ((i, pt) in pts.withIndex()) {
            val r = Math.hypot((pt.first - 12).toDouble(), (pt.second - 12).toDouble())
            assertEquals("point $i radius", if (i % 2 == 1) 3.2 else 11.5, r, 0.01)
        }
    }

    @Test
    fun redOnlyAtNinetyInBarAndTable() {
        assertEquals(0xFFF0716B.toInt(), barValueColor(barItem(lim("5h", 90.0), nowMs).red))
        assertEquals(0xFFECEEF1.toInt(), barValueColor(barItem(lim("5h", 89.9), nowMs).red))
        assertTrue(limitsRow(lim("5h", 90.0), nowMs, zone).usedRed)
        assertTrue(limitsRow(lim("5h", 90.0), nowMs, zone).outlookRed)
        assertFalse(limitsRow(lim("5h", 89.9), nowMs, zone).usedRed)
        assertFalse(limitsRow(lim("5h", 89.9), nowMs, zone).outlookRed)
    }

    // ------------------------------------------------- U4 limits toggle

    @Test
    fun toggleFlipsLimitsMode() {
        assertFalse(toggleLimits(true))
        assertTrue(toggleLimits(false))
    }

    @Test
    fun limitsPageVisibleFollowsToggledState() {
        // opening: false -> true -> page visible; closing: true -> false -> hidden
        val opened = toggleLimits(false)
        assertTrue(opened)
        assertTrue(limitsVisible(opened))
        val closed = toggleLimits(opened)
        assertFalse(closed)
        assertFalse(limitsVisible(closed))
    }
}

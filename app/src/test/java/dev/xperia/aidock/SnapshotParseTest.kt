package dev.xperia.aidock

import dev.xperia.aidock.data.BgAgent
import dev.xperia.aidock.data.BgKind
import dev.xperia.aidock.data.BgTask
import dev.xperia.aidock.data.LimitKind
import dev.xperia.aidock.data.NotificationKind
import dev.xperia.aidock.data.PetState
import dev.xperia.aidock.data.ProviderState
import dev.xperia.aidock.data.SessionState
import dev.xperia.aidock.data.SnapshotParser
import dev.xperia.aidock.data.Transport
import dev.xperia.aidock.data.UsbFallback
import java.net.InetAddress
import java.net.ServerSocket
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class SnapshotParseTest {

    private fun example(): String =
        requireNotNull(javaClass.getResourceAsStream("/contract_example.json"))
            .bufferedReader(Charsets.UTF_8).use { it.readText() }

    @Test
    fun parsesContractExample() {
        val s = SnapshotParser.parseSnapshot(example())
        assertEquals(1, s.schemaVersion)
        assertEquals("a1b2c3d4-e5f6-4a7b-8c9d-0e1f2a3b4c5d", s.streamId)
        assertEquals(42L, s.revision)
        assertEquals("2026-12-02T10:15:00Z", s.observedAt)
        assertEquals("Asia/Bangkok", s.timeZone)
        assertEquals("STUDIO-PC", s.hostName)
        assertEquals(PetState.WORRIED, s.petState)
        assertEquals(2, s.providers.size)
        assertEquals(1, s.counts.running)
        assertEquals(1, s.counts.waiting)
        assertEquals(1, s.counts.idle)
        assertEquals(2, s.notifications.size)
    }

    @Test
    fun providerClaudeFields() {
        val p = SnapshotParser.parseSnapshot(example()).providers[0]
        assertEquals("claude", p.id)
        assertEquals("Claude", p.displayName)
        assertEquals("logo_claude", p.logoKey)
        assertEquals("pet_claude_orange", p.petKey)
        assertEquals(ProviderState.OK, p.state)
        assertEquals(PetState.WORKING, p.petState)
        assertEquals("Max", p.planLabel)
        assertEquals(11, p.sessionTotal)
        assertEquals(2, p.sources.size)
        // round-2 fixture carries 4 limits (incl. Fable weekly with unknown window)
        assertEquals(4, p.limits.size)
        assertEquals(4, p.sessions.size)
        assertEquals(3, p.todayByModel.size)

        val codex = SnapshotParser.parseSnapshot(example()).providers[1]
        assertNull(codex.planLabel) // null = plan not observed
        assertEquals(0, codex.sessionTotal)
    }

    @Test
    fun costNullIsNotNullZero() {
        val p = SnapshotParser.parseSnapshot(example()).providers[0]
        assertEquals(14.73, p.totals.today.costUsd!!, 1e-9)
        // sevenDay costUsd: null = unpriced, NOT 0.0
        assertNull(p.totals.sevenDay.costUsd)
    }

    @Test
    fun missingSourceVsZero() {
        val s = SnapshotParser.parseSnapshot(example())
        val claude = s.providers[0]
        // usage_api produced data → real timestamp
        assertNotNull(claude.sources[0].freshness.lastSuccessAt)
        // local_log stale but has a real timestamp
        assertNotNull(claude.sources[1].freshness.lastSuccessAt)
        assertTrue(claude.sources[1].freshness.stale)
        assertEquals("log file not found since rotation", claude.sources[1].freshness.error)

        val codex = s.providers[1]
        // never produced data → null (missing), distinct from zero
        assertEquals(ProviderState.NO_DATA, codex.state)
        assertNull(codex.sources[0].freshness.lastSuccessAt)
        assertNull(codex.sources[1].freshness.lastSuccessAt)
        // zero usage with null cost — zeros are real zeros, cost still unpriced
        assertEquals(0L, codex.totals.today.totalTokens)
        assertNull(codex.totals.today.costUsd)
        assertEquals(0, codex.sessions.size)
        assertEquals(0, codex.limits.size)
    }

    // ------------------------------------- freshness errorKind/retryAfterSeconds

    @Test
    fun freshnessErrorKindAndRetryAfterSecondsFromExample() {
        val s = SnapshotParser.parseSnapshot(example())
        // claude usage_api: no error -> both fields absent
        assertNull(s.providers[0].sources[0].freshness.errorKind)
        assertNull(s.providers[0].sources[0].freshness.retryAfterSeconds)
        // claude local_log: explicit "unknown" kind, null retry
        assertEquals("unknown", s.providers[0].sources[1].freshness.errorKind)
        assertNull(s.providers[0].sources[1].freshness.retryAfterSeconds)
        // codex usage_api: sign_in_expired
        assertEquals("sign_in_expired", s.providers[1].sources[0].freshness.errorKind)
    }

    @Test
    fun freshnessErrorKindAndRetryAfterSecondsTolerant() {
        val json = """
            {"schemaVersion":1,"streamId":"x","revision":1,"observedAt":"t",
             "providers":[{"id":"p","displayName":"P","logoKey":"l","petKey":"k","state":"ok",
               "sources":[
                 {"id":"a","label":"A","freshness":{"stale":true,"error":"rate limited - retry in 4m","errorKind":"rate_limited","retryAfterSeconds":240}},
                 {"id":"b","label":"B","freshness":{"stale":true,"error":"e","errorKind":null,"retryAfterSeconds":null}},
                 {"id":"c","label":"C","freshness":{"stale":true,"error":"e"}},
                 {"id":"d","label":"D","freshness":{"stale":true,"error":"e","errorKind":"mystery","retryAfterSeconds":"soon"}}]}]}
        """.trimIndent()
        val f = SnapshotParser.parseSnapshot(json).providers[0].sources.map { it.freshness }
        assertEquals("rate_limited", f[0].errorKind)
        assertEquals(240.0, f[0].retryAfterSeconds!!, 1e-9)
        assertNull(f[1].errorKind) // JSON null -> null
        assertNull(f[1].retryAfterSeconds)
        assertNull(f[2].errorKind) // absent -> null (old agents)
        assertNull(f[2].retryAfterSeconds)
        assertEquals("unknown", f[3].errorKind) // unrecognized kind -> "unknown"
        assertNull(f[3].retryAfterSeconds) // non-number -> null
    }

    @Test
    fun limitWindows() {
        val limits = SnapshotParser.parseSnapshot(example()).providers[0].limits
        assertEquals(LimitKind.FIVE_HOUR, limits[0].kind)
        assertEquals(62.5, limits[0].usedPercent, 1e-9)
        assertEquals("2026-12-02T11:00:00Z", limits[0].resetsAt)
        assertEquals(18000.0, limits[0].windowSeconds!!, 1e-9)
        assertEquals(85.0, limits[0].elapsedPercent!!, 1e-9)
        assertEquals(LimitKind.WEEKLY, limits[1].kind)
        assertEquals(LimitKind.MODEL_WEEKLY, limits[2].kind)
        assertEquals(88.0, limits[2].usedPercent, 1e-9)
        assertEquals("Sonnet weekly", limits[2].label)
        // 4th window: unknown window shape stays null
        assertEquals(LimitKind.MODEL_WEEKLY, limits[3].kind)
        assertEquals("Fable weekly", limits[3].label)
        assertNull(limits[3].resetsAt)
        assertNull(limits[3].windowSeconds)
        assertNull(limits[3].elapsedPercent)
    }

    @Test
    fun sessionsAndTokens() {
        val sessions = SnapshotParser.parseSnapshot(example()).providers[0].sessions
        assertEquals(SessionState.WORKING, sessions[0].state)
        assertEquals(214000L, sessions[0].tokens)
        assertEquals("claude-sonnet-4", sessions[0].model)
        // round-2 session fields
        assertEquals("Bash", sessions[0].tool)
        assertEquals("Bash: gradlew assembleDebug", sessions[0].activity)
        assertEquals("2026-12-02T10:14:50Z", sessions[0].lastActivityAt)
        assertEquals("2026-12-02T09:58:12Z", sessions[0].startedAt)
        assertEquals("2026-12-02T10:14:31Z", sessions[0].turnStartedAt)
        assertEquals(19.4, sessions[0].lastTurnDurationSeconds!!, 1e-9)
        assertEquals(186240L, sessions[0].contextUsedTokens)
        assertEquals(200000L, sessions[0].contextSizeTokens)
        assertEquals(4.82, sessions[0].costUsd!!, 1e-9)

        // waiting session: null tool, no active turn, partial context
        assertEquals(SessionState.WAITING, sessions[1].state)
        assertNull(sessions[1].tool)
        assertEquals("Waiting for permission", sessions[1].activity)
        assertNull(sessions[1].turnStartedAt)
        assertNull(sessions[1].lastTurnDurationSeconds)
        assertNull(sessions[1].contextUsedTokens)
        assertEquals(200000L, sessions[1].contextSizeTokens)
        assertEquals(1.94, sessions[1].costUsd!!, 1e-9)

        assertEquals(SessionState.DONE, sessions[3].state)
        assertEquals(6.11, sessions[3].costUsd!!, 1e-9)
        assertNull(sessions[3].contextSizeTokens)
    }

    // -------------------------------------------------------------- C5.3 title

    @Test
    fun sessionTitleParsesWhenPresentAndStaysNullWhenAbsent() {
        val json = """
            {"schemaVersion":1,"streamId":"x","revision":1,"observedAt":"2026-12-02T10:15:00Z",
             "providers":[{"id":"p","displayName":"P","logoKey":"l","petKey":"k","state":"ok",
               "sessions":[
                 {"opaqueId":"s1","project":"pr","state":"working","lastActivity":"t","title":"Redesign the dock rail"},
                 {"opaqueId":"s2","project":"pr","state":"idle","lastActivity":"t","title":null},
                 {"opaqueId":"s3","project":"pr","state":"idle","lastActivity":"t"}]}]}
        """.trimIndent()
        val sessions = SnapshotParser.parseSnapshot(json).providers[0].sessions
        assertEquals("Redesign the dock rail", sessions[0].title)
        assertNull(sessions[1].title) // JSON null -> null
        assertNull(sessions[2].title) // absent -> null (old agents omit it)
    }

    @Test
    fun notifications() {
        val n = SnapshotParser.parseSnapshot(example()).notifications
        assertEquals(NotificationKind.WAITING, n[0].kind)
        assertEquals(NotificationKind.FINISHED, n[1].kind)
        assertEquals("claude", n[0].providerId)
        assertEquals("s-44b0d8e2", n[0].sessionId)
        assertEquals("Bash: npm test", n[0].activity)
        assertEquals("Bash: pytest -q", n[1].activity)
    }

    // ---------------------------------------------------- missing/null handling

    @Test
    fun minimalSnapshotDefaults() {
        val s = SnapshotParser.parseSnapshot("""{"schemaVersion":1,"streamId":"x","revision":1,"observedAt":"2026-12-02T10:15:00Z"}""")
        assertEquals(1, s.schemaVersion)
        assertTrue(s.providers.isEmpty())
        assertTrue(s.notifications.isEmpty())
        assertEquals(PetState.IDLE, s.petState) // absent → default
        assertEquals(0, s.counts.running)
        assertNull(s.timeZone)
    }

    @Test
    fun nullCostAndNullTokensStayNull() {
        val json = """
            {"schemaVersion":1,"streamId":"x","revision":2,"observedAt":"2026-12-02T10:15:00Z",
             "providers":[{"id":"p","displayName":"P","logoKey":"l","petKey":"k","state":"ok",
               "sources":[],"limits":[],
               "totals":{"today":{"inputTokens":1,"cacheReadTokens":0,"cacheWriteTokens":0,"outputTokens":0,"costUsd":null},
                         "sevenDay":{"inputTokens":0,"cacheReadTokens":0,"cacheWriteTokens":0,"outputTokens":0}},
               "todayByModel":[],
               "sessions":[{"opaqueId":"s1","project":"pr","state":"idle","lastActivity":"2026-12-02T10:00:00Z","model":null}],
               "counts":{"running":0,"waiting":0,"idle":1}}]}
        """.trimIndent()
        val p = SnapshotParser.parseSnapshot(json).providers[0]
        assertNull(p.totals.today.costUsd)
        assertNull(p.totals.sevenDay.costUsd) // absent field → null, not 0
        assertNull(p.sessions[0].tokens) // absent → null
        assertNull(p.sessions[0].model)
    }

    @Test
    fun oldShapeJsonStillParsesWithNullRound2Fields() {
        // pre-round-2 cache: none of the new fields present anywhere
        val json = """
            {"schemaVersion":1,"streamId":"old","revision":7,"observedAt":"2026-11-01T00:00:00Z",
             "providers":[{"id":"claude","displayName":"Claude","logoKey":"l","petKey":"k","state":"ok",
               "sources":[{"id":"usage_api","label":"Usage API","freshness":{"stale":false}}],
               "limits":[{"kind":"five_hour","usedPercent":10,"resetsAt":"2026-11-01T01:00:00Z","label":"5-hour"}],
               "totals":{"today":{"inputTokens":0,"cacheReadTokens":0,"cacheWriteTokens":0,"outputTokens":0,"costUsd":null},
                         "sevenDay":{"inputTokens":0,"cacheReadTokens":0,"cacheWriteTokens":0,"outputTokens":0,"costUsd":null}},
               "todayByModel":[],
               "sessions":[{"opaqueId":"s1","project":"pr","state":"working","lastActivity":"2026-11-01T00:00:00Z","model":"m","tokens":5}],
               "counts":{"running":1,"waiting":0,"idle":0}}],
             "counts":{"running":1,"waiting":0,"idle":0},
             "petState":"working",
             "notifications":[{"id":"n1","providerId":"claude","sessionId":"s1","project":"pr","kind":"waiting","occurredAt":"2026-11-01T00:00:00Z"}]}
        """.trimIndent()
        val s = SnapshotParser.parseSnapshot(json)
        assertNull(s.hostName)
        val p = s.providers[0]
        assertNull(p.planLabel)
        assertNull(p.sessionTotal)
        assertNull(p.limits[0].windowSeconds)
        assertNull(p.limits[0].elapsedPercent)
        val sess = p.sessions[0]
        assertNull(sess.tool)
        assertNull(sess.activity)
        assertNull(sess.lastActivityAt)
        assertNull(sess.startedAt)
        assertNull(sess.turnStartedAt)
        assertNull(sess.lastTurnDurationSeconds)
        assertNull(sess.contextUsedTokens)
        assertNull(sess.contextSizeTokens)
        assertNull(sess.costUsd)
        assertEquals(5L, sess.tokens) // legacy fields keep working
        assertNull(s.notifications[0].activity)
    }

    @Test
    fun unknownFieldsIgnored() {
        val json = """{"schemaVersion":1,"streamId":"x","revision":1,"observedAt":"t","futureField":{"a":1},"providers":[]}"""
        val s = SnapshotParser.parseSnapshot(json)
        assertEquals(1, s.revision.toInt())
        assertFalse(s.providers.isNotEmpty())
    }

    @Test
    fun unknownEnumValuesDoNotCrash() {
        val json = """{"schemaVersion":1,"streamId":"x","revision":1,"observedAt":"t",
            "petState":"dancing",
            "providers":[{"id":"p","displayName":"P","logoKey":"l","petKey":"k","state":"mystery",
              "sessions":[{"opaqueId":"s","project":"","state":"zzz","lastActivity":"t"}],
              "limits":[{"kind":"monthly","usedPercent":50,"label":"M"}]}]}"""
        val s = SnapshotParser.parseSnapshot(json)
        assertEquals(PetState.IDLE, s.petState)
        assertEquals(ProviderState.OK, s.providers[0].state)
        assertEquals(SessionState.IDLE, s.providers[0].sessions[0].state)
        assertEquals(LimitKind.FIVE_HOUR, s.providers[0].limits[0].kind)
    }

    @Test
    fun overOneHundredPercentAllowed() {
        val json = """{"schemaVersion":1,"streamId":"x","revision":1,"observedAt":"t",
            "providers":[{"id":"p","displayName":"P","logoKey":"l","petKey":"k","state":"ok",
              "limits":[{"kind":"weekly","usedPercent":127.5,"label":"W"}]}]}"""
        val l = SnapshotParser.parseSnapshot(json).providers[0].limits[0]
        assertEquals(127.5, l.usedPercent, 1e-9)
    }

    @Test
    fun demoFlagExposed() {
        // G25.2: agent marks demo snapshots with "demo": true (top level).
        assertFalse(SnapshotParser.parseSnapshot(example()).isDemo) // absent -> false
        val base = """{"schemaVersion":1,"streamId":"x","revision":1,"observedAt":"t","providers":[]"""
        assertTrue(SnapshotParser.parseSnapshot("""$base,"demo":true}""").isDemo)
        assertFalse(SnapshotParser.parseSnapshot("""$base,"demo":false}""").isDemo)
    }

    // ------------------------------------------------------------ G24 lanAddress

    @Test
    fun lanAddressParsesWhenPresentAndStaysNullWhenAbsent() {
        val base = """{"schemaVersion":1,"streamId":"x","revision":1,"observedAt":"t","providers":[]"""
        assertEquals(
            "192.168.1.50",
            SnapshotParser.parseSnapshot("""$base,"lanAddress":"192.168.1.50"}""").lanAddress,
        )
        assertNull(SnapshotParser.parseSnapshot("""$base,"lanAddress":null}""").lanAddress)
        assertNull(SnapshotParser.parseSnapshot("""$base}""").lanAddress) // absent (old agent)
    }
}

/**
 * G24 LAN -> USB switch-back decision + probe (pure JVM; the watchdog
 * thread in ApiClient itself needs android.* and is not unit-testable here).
 * R4: the probe is AUTHENTICATED pinned-TLS + 200 — bare TCP never counts.
 */
class UsbFallbackTest {

    /**
     * Robolectric's init (any earlier class in this worker) prepends
     * android-all's Conscrypt/BC providers to the JVM-global Security list
     * (see ApiClientPairingRaceTest); Conscrypt's handshake blocks forever on
     * a bare TCP server instead of honouring the probe's SO_TIMEOUT. Restore
     * the JDK TLS stack before probing.
     */
    @Before
    fun restoreJdkTlsProviders() {
        java.security.Security.removeProvider("Conscrypt")
        java.security.Security.removeProvider("BC")
    }

    /** Synthetic probe token (fixture, not a secret). */
    private val token = "test-token-0123456789"

    /** Valid test cert used as the probe pin (fixture shared with LanTlsTest). */
    private val loopPem: ByteArray
        get() = checkNotNull(javaClass.getResourceAsStream("/loop_cert.pem")) {
            "missing fixture /loop_cert.pem"
        }.readBytes()

    @Test
    fun switchesBackOnlyWhileOnLanWithUsbUp() {
        assertTrue(UsbFallback.shouldSwitchToUsb(Transport.LAN, usbReachable = true))
        assertFalse(UsbFallback.shouldSwitchToUsb(Transport.LAN, usbReachable = false))
        assertFalse(UsbFallback.shouldSwitchToUsb(Transport.USB, usbReachable = true))
        assertFalse(UsbFallback.shouldSwitchToUsb(Transport.NONE, usbReachable = true))
    }

    @Test
    fun bareTcpAcceptDoesNotCountAsAuthenticatedUsb() {
        // A listening bare-TCP server (plain-HTTP impostor included) must
        // NOT count: only a pinned-TLS handshake + 200 is an USB endpoint.
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
            val port = server.localPort
            assertFalse(UsbFallback.reachable(port, token, loopPem))
            assertFalse(UsbFallback.reachable(port, token, null)) // no pin: fail closed
            assertFalse(UsbFallback.shouldSwitchToUsb(Transport.LAN, false))
        }
    }

    @Test
    fun reachableIsFalseWhenNothingListens() {
        // A port that was just closed: the probe must fail fast, never throw.
        val port = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
            .use { it.localPort }
        assertFalse(UsbFallback.reachable(port, token, loopPem))
    }
}

/** R4 static policy: the /end POST path never falls back to plain HTTP. */
class ToastViewSourceTest {

    @Test
    fun endPathNeverUsesPlainHttpLoopback() {
        val candidates = listOf(
            "src/main/java/dev/xperia/aidock/ui/ToastView.kt",
            "app/src/main/java/dev/xperia/aidock/ui/ToastView.kt",
        )
        val file = candidates.map { java.io.File(it) }.firstOrNull { it.exists() }
        assertNotNull("ToastView.kt not found from ${java.io.File(".").absolutePath}", file)
        val text = file!!.readText(Charsets.UTF_8)
        assertFalse(text.contains("http://127.0.0.1"))
        assertTrue(text.contains("https://127.0.0.1"))
    }

    // -------------------------------------------------- G27 background work

    private fun bgSnap(sessionJson: String): String =
        """
        {"schemaVersion":1,"streamId":"x","revision":1,"observedAt":"2026-12-02T10:15:00Z",
         "providers":[{"id":"p","displayName":"P","logoKey":"l","petKey":"k","state":"ok",
           "sessions":[$sessionJson]}]}
        """.trimIndent()

    @Test
    fun bgParsesFullShapeWithPublishAnchor() {
        val s = SnapshotParser.parseSnapshot(
            bgSnap(
                """{"opaqueId":"s1","project":"pr","state":"background","lastActivity":"t",
                   "bg":{"tasks":[{"title":"build apk","kind":"shell","elapsedS":42},
                                  {"title":"round-4d build watch","kind":"monitor","elapsedS":10,"expiresInS":1620}],
                         "agents":[{"title":"deep scan","model":"sonnet-5-5","elapsedS":42},
                                   {"title":"no model","model":null,"elapsedS":7}]}}""",
            ),
        ).providers[0].sessions[0]
        assertEquals(SessionState.BACKGROUND, s.state) // wire "background" -> BACKGROUND
        val bg = requireNotNull(s.bg)
        assertEquals(
            listOf(BgTask("build apk", BgKind.SHELL, 42, null), BgTask("round-4d build watch", BgKind.MONITOR, 10, 1620)),
            bg.tasks,
        )
        assertEquals(listOf(BgAgent("deep scan", "sonnet-5-5", 42), BgAgent("no model", null, 7)), bg.agents)
        // the publish instant is the local tick anchor
        assertEquals(java.time.Instant.parse("2026-12-02T10:15:00Z").toEpochMilli(), bg.observedAtMs)
    }

    @Test
    fun bgAbsentOrNullIsNull() {
        val sessions = SnapshotParser.parseSnapshot(
            bgSnap(
                """{"opaqueId":"s1","project":"pr","state":"idle","lastActivity":"t"},
                   {"opaqueId":"s2","project":"pr","state":"idle","lastActivity":"t","bg":null},
                   {"opaqueId":"s3","project":"pr","state":"idle","lastActivity":"t","bg":5}""",
            ),
        ).providers[0].sessions
        assertNull(sessions[0].bg) // absent -> null (old agents)
        assertNull(sessions[1].bg) // JSON null -> null
        assertNull(sessions[2].bg) // non-object bg -> null, no crash
    }

    @Test
    fun bgToleratesMissingAndBadFields() {
        val s = SnapshotParser.parseSnapshot(
            bgSnap(
                """{"opaqueId":"s1","project":"pr","state":"background","lastActivity":"t",
                   "bg":{"tasks":[{"title":"only a title"},
                                  {"kind":"what","elapsedS":-5,"expiresInS":"soon"},
                                  {"kind":"monitor","elapsedS":3},
                                  42,
                                  null],
                         "agents":[{"elapsedS":12}]}}""",
            ),
        ).providers[0].sessions[0]
        val bg = requireNotNull(s.bg)
        assertEquals(3, bg.tasks.size) // non-object entries dropped
        assertEquals(BgTask("only a title", BgKind.SHELL, 0, null), bg.tasks[0])
        assertEquals(BgKind.SHELL, bg.tasks[1].kind) // unknown kind -> SHELL
        assertEquals(0L, bg.tasks[1].elapsedS) // negative coerced to 0
        assertEquals(0L, bg.tasks[1].expiresInS) // garbage number tolerated
        assertEquals(BgTask("", BgKind.MONITOR, 3, null), bg.tasks[2]) // monitor without expiry
        assertEquals(listOf(BgAgent("", null, 12)), bg.agents)
    }

    @Test
    fun bgEmptyObjectIsZeroRunning() {
        val bg = requireNotNull(
            SnapshotParser.parseSnapshot(
                bgSnap("""{"opaqueId":"s1","project":"pr","state":"background","lastActivity":"t","bg":{}}"""),
            ).providers[0].sessions[0].bg,
        )
        assertTrue(bg.tasks.isEmpty())
        assertTrue(bg.agents.isEmpty())
    }
}

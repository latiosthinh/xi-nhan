package dev.xperia.aidock.data

import android.content.Context
import android.os.Handler
import android.os.Looper
import dev.xperia.aidock.ui.I18n
import java.io.BufferedReader
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.net.ConnectException
import java.net.HttpURLConnection
import java.net.NoRouteToHostException
import java.net.URL
import java.net.URLEncoder
import java.net.UnknownHostException
import java.security.cert.CertificateException
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLException
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.X509TrustManager
import org.json.JSONObject

/** Which base the client is currently talking to. USB = adb-reverse loopback. */
enum class Transport { USB, LAN, NONE }

enum class ConnState { CONNECTING, LIVE_USB, LIVE_LAN, RECONNECTING, OFFLINE, AUTH_ERROR }

/** `POST /v1/sessions/{opaqueId}/open` outcome (contract/v1.md). */
sealed class OpenResult {
    /** `focused: true`; [windowTitle] is the focused window's title (null when absent). */
    data class Focused(val windowTitle: String?) : OpenResult()

    /**
     * `focused: false` — [reason] is the bounded code
     * (`session_gone` | `no_process`/`ambiguous_window`/`window_gone`/`foreground_denied` |
     * `timeout`), null when absent (demo).
     */
    data class NotFocused(val reason: String?) : OpenResult()

    /** Transport/HTTP failure; [reason] human-readable and safe to show. */
    data class Failed(val reason: String) : OpenResult()
}

/** `POST /v1/sessions/{opaqueId}/new` outcome (contract/v1.md). */
sealed class NewResult {
    /** `started: true`; [project] is the project the new session runs in. */
    data class Started(val project: String?) : NewResult()

    /** `started: false` — [reason] is the bounded code (null when absent, demo). */
    data class NotStarted(val reason: String?) : NewResult()

    /** Transport/HTTP failure; [reason] human-readable and safe to show. */
    data class Failed(val reason: String) : NewResult()
}

/** Non-200/409 `new` response: `{"started": false, "reason": ...}` or `PC error (<code>)`. */
fun newErrorResult(code: Int, body: String): NewResult {
    val o = runCatching { JSONObject(body) }.getOrNull()
    if (o != null && !o.optBoolean("started", true)) {
        val reason = o.optString("reason").takeIf { it.isNotBlank() }
        if (reason != null) return NewResult.NotStarted(reason)
    }
    return NewResult.Failed(I18n.t.pcError(code.toString()))
}

/** A 200 `new` body: `{"started": true, "project": ...}`; anything else is not started. */
fun parseNewResult(body: String): NewResult {
    val o = JSONObject(body)
    return if (o.optBoolean("started", false)) {
        NewResult.Started(o.optString("project").takeIf { it.isNotBlank() })
    } else {
        NewResult.NotStarted(o.optString("reason").takeIf { it.isNotBlank() })
    }
}

/**
 * F5: non-200 open response. The agent's error bodies are
 * `{"focused": false, "reason": "<code>"}` (404 session_gone, 409 window
 * reasons, 503 timeout); anything else becomes `PC error (<code>)` — never
 * a raw code. Testable without HTTP.
 */
fun openErrorResult(code: Int, body: String): OpenResult {
    val o = runCatching { JSONObject(body) }.getOrNull()
    if (o != null && !o.optBoolean("focused", true)) {
        val reason = o.optString("reason").takeIf { it.isNotBlank() }
        if (reason != null) return OpenResult.NotFocused(reason)
    }
    return OpenResult.Failed(I18n.t.pcError(code.toString()))
}

/**
 * Snapshot fetch + SSE stream client. Contract: contract/v1.md.
 *
 * Threading: all network + JSON parsing happens on background threads
 * (1 executor for one-shot snapshot fetches, 1 dedicated SSE reader thread).
 * Listener callbacks are always posted to the main thread.
 *
 * Connect order (unchanged): `https://127.0.0.1:<port>` first (works when
 * `adb reverse` is up), then the configured LAN endpoint
 * `https://<address>:<port>`. Switch times are unchanged too: USB -> LAN on
 * stream death (1 s backoff), LAN -> USB on the 5 s watchdog (within 10 s).
 *
 * TLS (R4): BOTH endpoints are HTTPS behind the SAME provisioned agent
 * certificate (`files/lan_cert.pem`, pushed by Install-Dock.ps1) via
 * [applyLanTls] / [LanTls] — never the platform trust store. The loopback
 * listener speaks TLS with that same cert, so the USB bearer is only ever
 * sent AFTER a pinned handshake has authenticated the agent: a plain-HTTP
 * impostor on the phone's loopback port (or any peer without the pinned
 * cert) never receives the token, which is valid for LAN session
 * reads/actions. Missing/invalid pin fails closed (that endpoint drops
 * through to offline/last-good). The provisioned cert is the trust anchor;
 * the hostname verifier accepts the loopback base (127.0.0.1) and the
 * configured LAN address.
 *
 * SSE lifecycle: [start]/[stop] are synchronized and bump a generation
 * counter; each `sseLoop` captures its generation and exits as soon as it
 * is stale (checked around every read/await), so a still-dying loop can
 * never double with a restarted one or fire a notification twice.
 */
class ApiClient private constructor(
    context: Context,
    private val settings: Settings,
) {

    interface Listener {
        /** [fromCache] = rendered from offline cache (possibly stale). */
        fun onSnapshot(snapshot: Snapshot, fromCache: Boolean)
        fun onConnection(state: ConnState, transport: Transport)
        fun onNotification(notification: NotificationItem)
    }

    private val appContext = context.applicationContext
    private val cache = SnapshotCache(appContext.filesDir)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val listeners = CopyOnWriteArrayList<Listener>()

    private val httpExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "aidock-http").apply { isDaemon = true }
    }
    private var sseThread: Thread? = null
    private val running = AtomicBoolean(false)

    /**
     * SSE loop generation. Bumped by [start] and [stop]; a loop captures its
     * generation at entry and exits once it no longer matches, so a thread
     * still blocked in `readLine()` after [stop] can never process events
     * (or fire notifications) alongside a loop spawned by a later [start].
     */
    private val generation = AtomicInteger(0)

    private fun isCurrent(gen: Int): Boolean =
        running.get() && generation.get() == gen

    @Volatile var snapshot: Snapshot? = null
        private set

    @Volatile var connState: ConnState = ConnState.CONNECTING
        private set

    @Volatile var transport: Transport = Transport.NONE
        private set

    /** SSE reconnect cursor (Last-Event-ID). Null until first id: seen. */
    @Volatile private var lastEventId: String? = null

    /** Baseline stream; a change means re-baseline (drop revision continuity). */
    @Volatile private var streamId: String? = null

    /** Bounded in-app notification history (snapshot seed + SSE events). */
    private val history = NotificationHistory(cap = 50)

    /**
     * G24: LAN -> USB switch-back watchdog. One daemon thread for the
     * client's lifetime ([ApiClient] is a process-wide singleton); it idles
     * while stopped. Every 2 s while running on LAN it probes the USB base
     * with an AUTHENTICATED pinned-TLS request ([UsbFallback.reachable]) —
     * only a pinned handshake + valid 200 switches back, a bare TCP connect
     * never does. The SSE loop then restarts so the USB-first endpoint order
     * takes over (the stale loop is generation-guarded). USB -> LAN is
     * already fast: the stream dies on unplug, backoff is 1 s, USB refuses,
     * LAN serves.
     */
    private val usbWatchdog = Thread({ usbWatchdogLoop() }, "aidock-usb-watch")
        .apply { isDaemon = true }

    init {
        usbWatchdog.start()
    }

    fun addListener(l: Listener) {
        listeners.add(l)
        // Replay current state so late attachers (DetailActivity) render immediately.
        val snap = snapshot
        val state = connState
        val t = transport
        mainHandler.post {
            if (snap != null) l.onSnapshot(snap, false)
            l.onConnection(state, t)
        }
    }

    fun removeListener(l: Listener) {
        listeners.remove(l)
    }

    /** Idempotent start: seed UI from cache, fetch fresh snapshot, open SSE. */
    @Synchronized
    fun start() {
        if (!running.compareAndSet(false, true)) return
        // Offline cache first — instant paint, marked fromCache. G25.2/R7:
        // only for the app's CURRENT pairing; another PC's cache is ignored
        // (treated as no cache) even on the same host:port.
        httpExecutor.execute {
            cache.readFor(pairingId())?.let { json ->
                runCatching { SnapshotParser.parseSnapshot(json) }.getOrNull()?.let { snap ->
                    snapshot = snap
                    streamId = snap.streamId
                    post { l -> l.onSnapshot(snap, true) }
                }
            }
            fetchSnapshot()
        }
        restartSse()
    }

    /**
     * Generation bump + fresh [sseLoop]: the previous loop sees a stale
     * generation and exits (it can never process another event). Shared by
     * [start] and the G24 LAN -> USB watchdog.
     */
    @Synchronized
    private fun restartSse() {
        if (!running.get()) return
        val gen = generation.incrementAndGet()
        sseThread?.interrupt()
        sseThread = Thread({ sseLoop(gen) }, "aidock-sse").apply {
            isDaemon = true
            start()
        }
    }

    /** G24 watchdog body: authenticated USB probe every 2 s while live on LAN. */
    private fun usbWatchdogLoop() {
        while (true) {
            try {
                Thread.sleep(UsbFallback.WATCH_INTERVAL_MS)
            } catch (_: InterruptedException) {
                return
            }
            if (!running.get() || transport != Transport.LAN) continue
            val usbUp = UsbFallback.reachable(
                port = settings.serverPort,
                token = settings.token,
                pinnedPem = readLanCertPem(),
            )
            if (UsbFallback.shouldSwitchToUsb(transport, usbUp)) {
                restartSse()
            }
        }
    }

    /**
     * Deterministic stop: bumps the generation (a stale loop can never
     * process another event, even if `readLine()` keeps it blocked up to
     * the 35 s read timeout) and interrupts the current thread. Synchronized
     * with [start] so we can never interrupt a freshly spawned loop.
     */
    @Synchronized
    fun stop() {
        if (!running.compareAndSet(true, false)) return
        generation.incrementAndGet()
        sseThread?.interrupt()
        sseThread = null
    }

    /** Newest-first bounded notification history for Detail/history UI. */
    fun notifications(): List<NotificationItem> = history.list()

    /** Force a snapshot refetch (e.g. after settings change). */
    fun refresh() {
        if (!running.get()) return
        httpExecutor.execute { fetchSnapshot() }
    }

    // ----------------------------------------------------------- session open

    /**
     * `POST /v1/sessions/{opaqueId}/open` (contract/v1.md): focus the
     * session's window on the PC. Empty body, same bearer auth and
     * USB-first endpoint order as the snapshot fetch. Runs on the HTTP
     * executor; [onDone] is posted to the main thread exactly once. A POST
     * whose response is lost is never retried — only a fresh [openSession]
     * call sends another.
     */
    fun openSession(opaqueId: String, onDone: (OpenResult) -> Unit) {
        httpExecutor.execute {
            val result = tryOpenSession(opaqueId)
            mainHandler.post { onDone(result) }
        }
    }

    private fun tryOpenSession(opaqueId: String): OpenResult {
        var failure: OpenResult = OpenResult.Failed(I18n.t.couldNotReachPc)
        var sawAuthError = false
        val path = URLEncoder.encode(opaqueId, "UTF-8").replace("+", "%20")
        for ((base, _) in endpoints()) {
            val conn = try {
                openPost("$base/v1/sessions/$path/open").also { applyLanTls(it, base) }
            } catch (e: Exception) {
                if (preSendFailure(e)) continue
                return OpenResult.Failed(I18n.t.couldNotReachPc)
            }
            try {
                val code = conn.responseCode
                val body = (if (code in 200..299) conn.inputStream else conn.errorStream)
                    ?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
                runCatching { conn.disconnect() }
                when {
                    code == 200 ->
                        return runCatching { parseOpenResult(body) }
                            .getOrElse { OpenResult.Failed(I18n.t.badResponse) }
                    code == 401 -> {
                        sawAuthError = true
                        continue
                    }
                    else -> {
                        // F5: agent error bodies carry {"focused": false, "reason": ...}.
                        failure = openErrorResult(code, body)
                        continue
                    }
                }
            } catch (e: Exception) {
                runCatching { conn.disconnect() }
                // The POST may already have been sent; a lost response is
                // never retried. Only provably-unsent failures fall through.
                if (preSendFailure(e)) continue
                return OpenResult.Failed(I18n.t.couldNotReachPc)
            }
        }
        return if (sawAuthError) OpenResult.Failed(I18n.t.notAuthorized) else failure
    }

    private fun parseOpenResult(body: String): OpenResult {
        val o = JSONObject(body)
        return if (o.optBoolean("focused", false)) {
            OpenResult.Focused(o.optString("windowTitle").takeIf { it.isNotBlank() })
        } else {
            OpenResult.NotFocused(o.optString("reason").takeIf { it.isNotBlank() })
        }
    }

    /**
     * `POST /v1/sessions/{opaqueId}/new` (contract/v1.md): start a new Claude
     * Code session at the session's own folder on the PC. Same transport as
     * [openSession]: empty body, bearer auth, USB-first endpoints, a lost
     * response is never retried. [onDone] runs on the main thread once.
     */
    fun newSession(opaqueId: String, onDone: (NewResult) -> Unit) {
        httpExecutor.execute {
            val result = tryNewSession(opaqueId)
            mainHandler.post { onDone(result) }
        }
    }

    private fun tryNewSession(opaqueId: String): NewResult {
        var failure: NewResult = NewResult.Failed(I18n.t.couldNotReachPc)
        var sawAuthError = false
        val path = URLEncoder.encode(opaqueId, "UTF-8").replace("+", "%20")
        for ((base, _) in endpoints()) {
            val conn = try {
                openPost("$base/v1/sessions/$path/new").also { applyLanTls(it, base) }
            } catch (e: Exception) {
                if (preSendFailure(e)) continue
                return NewResult.Failed(I18n.t.couldNotReachPc)
            }
            try {
                val code = conn.responseCode
                val body = (if (code in 200..299) conn.inputStream else conn.errorStream)
                    ?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
                runCatching { conn.disconnect() }
                when {
                    code == 200 ->
                        return runCatching { parseNewResult(body) }
                            .getOrElse { NewResult.Failed(I18n.t.badResponse) }
                    code == 401 -> {
                        sawAuthError = true
                        continue
                    }
                    else -> {
                        failure = newErrorResult(code, body)
                        continue
                    }
                }
            } catch (e: Exception) {
                runCatching { conn.disconnect() }
                if (preSendFailure(e)) continue
                return NewResult.Failed(I18n.t.couldNotReachPc)
            }
        }
        return if (sawAuthError) NewResult.Failed(I18n.t.notAuthorized) else failure
    }

    // ---------------------------------------------------------------- snapshot

    private fun fetchSnapshot() {
        var sawAuthError = false
        for ((base, t) in endpoints()) {
            if (!running.get()) return
            try {
                val conn = openGet("$base/v1/snapshot", sse = false)
                // V8: identity captured where the pinned handshake
                // authenticates the connection; never re-read at cache write.
                val authPairing = applyLanTls(conn, base)
                val code = conn.responseCode
                if (code == 401) {
                    conn.disconnect()
                    sawAuthError = true
                    setConnState(ConnState.AUTH_ERROR, t)
                    continue
                }
                if (code != 200) {
                    conn.disconnect()
                    continue
                }
                val body = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                conn.disconnect()
                acceptSnapshot(body, fromSse = false, authPairing)
                setConnState(if (t == Transport.USB) ConnState.LIVE_USB else ConnState.LIVE_LAN, t)
                return
            } catch (_: Exception) {
                // try next endpoint
            }
        }
        if (!sawAuthError) {
            // Keep last-good snapshot; just surface reachability.
            setConnState(
                if (snapshot != null) ConnState.RECONNECTING else ConnState.OFFLINE,
                Transport.NONE,
            )
        }
    }

    // internal: exercised by ApiClientPairingRaceTest (V8 race seam).
    internal fun acceptSnapshot(json: String, fromSse: Boolean, authPairing: String) {
        val snap = runCatching { SnapshotParser.parseSnapshot(json) }.getOrNull() ?: return
        // G24 DHCP: the phone learns the PC's LAN IPv4 from the snapshot (any
        // snapshot — typically the one fetched over USB after an IP change)
        // and re-pins its LAN endpoint there. Persisted by [Settings].
        snap.lanAddress?.trim()?.takeIf { it.isNotEmpty() }?.let { addr ->
            if (addr != settings.serverAddress) settings.serverAddress = addr
        }
        val prevStream = streamId
        if (prevStream != null && prevStream != snap.streamId) {
            // New baseline: discard prior revision/continuity state.
            lastEventId = null
        }
        streamId = snap.streamId
        history.seed(snap.notifications)
        if (fromSse) {
            // SSE events carry id: = revision; parser already tracks it, but a
            // snapshot without an id field still advances the cursor.
            if (lastEventId == null) lastEventId = snap.revision.toString()
        } else {
            lastEventId = snap.revision.toString()
        }
        snapshot = snap
        // G25.2/R7: demo snapshots are synthetic — never cached. Cache is
        // keyed to the PAIRING identity (cert fingerprint / token hash) so
        // another pairing's data never shows, even on the same host:port.
        // V8: [authPairing] is the identity captured when THIS connection's
        // pinned handshake authenticated it — a reprovisioning between
        // connection open and response delivery must never re-attribute the
        // snapshot to the new pairing.
        if (!snap.isDemo) cache.write(json, authPairing)
        post { l -> l.onSnapshot(snap, false) }
        // Surface notifications embedded in the snapshot as events too? No —
        // contract: snapshot.notifications is a bounded list for seeding UI,
        // not a re-announcement stream. Banner only fires from SSE notification.
    }

    // -------------------------------------------------------------------- SSE

    private fun sseLoop(gen: Int) {
        var attempt = 0
        while (isCurrent(gen)) {
            var gotData = false
            var authError = false
            for ((base, t) in endpoints()) {
                if (!isCurrent(gen)) return
                try {
                    gotData = readSse(base, t, gen)
                    authError = connState == ConnState.AUTH_ERROR
                    // readSse returned => stream ended (EOF or error); fall to backoff
                    break
                } catch (e: AuthException) {
                    if (!isCurrent(gen)) return
                    authError = true
                    setConnState(ConnState.AUTH_ERROR, t)
                    break
                } catch (_: Exception) {
                    // endpoint failed; try next
                }
            }
            if (!isCurrent(gen)) return
            if (gotData) attempt = 0 else attempt = (attempt + 1).coerceAtMost(5)
            if (!authError && connState != ConnState.AUTH_ERROR) {
                setConnState(
                    if (snapshot != null) ConnState.RECONNECTING else ConnState.OFFLINE,
                    Transport.NONE,
                )
            }
            // Exponential backoff, cap 5s (G25.4 fast reconnect): 1s,2s,4s,5s,5s..
            val delayMs = minOf(5_000L, 1_000L shl attempt)
            try {
                Thread.sleep(delayMs)
            } catch (_: InterruptedException) {
                return
            }
        }
    }

    /**
     * One SSE connection. Returns true if any event was read (stream was alive).
     * Throws [AuthException] on 401. Exits immediately (drops the line) when
     * [gen] goes stale, so a dying loop never processes events.
     */
    private fun readSse(base: String, t: Transport, gen: Int): Boolean {
        val conn = openGet("$base/v1/events", sse = true)
        // V8: identity captured at handshake; every snapshot this stream
        // delivers caches under it even if the pin changes mid-stream.
        val authPairing = applyLanTls(conn, base)
        // Resume cursor from previous connection within the same stream.
        // Must be set before the first getResponseCode() (which connects).
        lastEventId?.let { conn.setRequestProperty("Last-Event-ID", it) }
        val code = conn.responseCode
        if (!isCurrent(gen)) {
            conn.disconnect()
            return false
        }
        if (code == 401) {
            conn.disconnect()
            throw AuthException()
        }
        if (code != 200) {
            conn.disconnect()
            throw IllegalStateException("SSE HTTP $code")
        }
        setConnState(if (t == Transport.USB) ConnState.LIVE_USB else ConnState.LIVE_LAN, t)
        val parser = SseParser()
        var got = false
        try {
            val reader: BufferedReader =
                conn.inputStream.bufferedReader(Charsets.UTF_8)
            while (isCurrent(gen)) {
                val line = reader.readLine() ?: break // EOF
                // Re-check after the (possibly long) blocking read: a loop
                // invalidated by stop()/restart must not process this line.
                if (!isCurrent(gen)) break
                val ev = parser.feed(line) ?: continue
                lastEventId = parser.lastEventId ?: lastEventId
                got = true
                when (ev.event) {
                    "snapshot" -> acceptSnapshot(ev.data, fromSse = true, authPairing)
                    "notification" -> {
                        runCatching { SnapshotParser.parseNotification(ev.data) }
                            .getOrNull()
                            ?.let { n ->
                                history.add(n)
                                post { l -> l.onNotification(n) }
                            }
                    }
                    "heartbeat" -> { /* keep-alive; id: already updated cursor */ }
                }
            }
        } finally {
            runCatching { conn.disconnect() }
        }
        return got
    }

    private class AuthException : Exception("401 unauthorized")

    // ---------------------------------------------------------------- helpers

    /** USB-first endpoint order: pinned-TLS loopback, then configured LAN (HTTPS). */
    private fun endpoints(): List<Pair<String, Transport>> {
        val port = settings.serverPort
        val out = ArrayList<Pair<String, Transport>>(2)
        out.add("https://127.0.0.1:$port" to Transport.USB)
        val addr = settings.serverAddress
        if (addr.isNotBlank()) {
            out.add("https://$addr:$port" to Transport.LAN)
        }
        return out
    }

    /**
     * Cache identity: the PAIRING (R7) — [SnapshotCache.pairingIdentity]
     * over the provisioned cert pin (preferred) or a hash of the token.
     */
    private fun pairingId(): String =
        SnapshotCache.pairingIdentity(readLanCertPem(), settings.token)

    private fun openGet(url: String, sse: Boolean): HttpURLConnection {
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.connectTimeout = 5_000
        conn.readTimeout = if (sse) 35_000 else 15_000
        conn.requestMethod = "GET"
        conn.setRequestProperty("Authorization", "Bearer ${settings.token}")
        if (sse) {
            conn.setRequestProperty("Accept", "text/event-stream")
            conn.setRequestProperty("Cache-Control", "no-cache")
        }
        return conn
    }

    /** POST with empty body (contract: `Content-Length: 0`) and the same bearer auth. */
    private fun openPost(url: String): HttpURLConnection {
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.connectTimeout = 5_000
        conn.readTimeout = 15_000
        conn.requestMethod = "POST"
        conn.doOutput = true
        conn.setFixedLengthStreamingMode(0)
        conn.setRequestProperty("Authorization", "Bearer ${settings.token}")
        return conn
    }

    /** Failures where the POST provably never left the device. */
    private fun preSendFailure(e: Throwable): Boolean =
        e is ConnectException || e is NoRouteToHostException ||
            e is UnknownHostException || e is SSLException

    /**
     * Pinned TLS for every HTTPS base (USB loopback + LAN) (R4). Installs a
     * socket factory that trusts ONLY the provisioned agent certificate read
     * from `files/lan_cert.pem` (public cert pushed by Install-Dock.ps1)
     * plus a hostname verifier scoped to the loopback base (127.0.0.1) and
     * the provisioned `settings.serverAddress` — the cert is the trust
     * anchor. Never falls back to platform trust: a missing/invalid pin
     * throws before any bearer is sent, which the caller treats like any
     * other endpoint failure (drops through to offline/last-good).
     *
     * V8: returns the PAIRING identity captured from the pin used to
     * authenticate THIS connection (the pin read above — the same bytes the
     * handshake trusts). Callers carry it to the cache write so a pin change
     * after this point never re-attributes an in-flight response.
     *
     * internal: exercised by ApiClientPairingRaceTest (V8 race seam).
     */
    internal fun applyLanTls(conn: HttpURLConnection, base: String): String {
        if (!base.startsWith("https://") || conn !is HttpsURLConnection) {
            return SnapshotCache.pairingIdentity(null, settings.token)
        }
        val pem = readLanCertPem()
            ?: throw IOException("LAN certificate not provisioned ($LAN_CERT_FILE)")
        conn.sslSocketFactory = try {
            LanTls.socketFactory(pem)
        } catch (e: Exception) {
            throw IOException("LAN certificate invalid ($LAN_CERT_FILE)", e)
        }
        conn.hostnameVerifier = LanTls.hostnameVerifier(settings.serverAddress)
        return SnapshotCache.pairingIdentity(pem, settings.token)
    }

    /** Provisioned agent public cert, or null when not provisioned (fail closed). */
    private fun readLanCertPem(): ByteArray? = try {
        File(appContext.filesDir, LAN_CERT_FILE).readBytes()
    } catch (_: Exception) {
        null
    }

    private fun setConnState(state: ConnState, t: Transport) {
        if (connState == state && transport == t) return
        connState = state
        transport = if (state == ConnState.LIVE_USB || state == ConnState.LIVE_LAN) t else Transport.NONE
        post { l -> l.onConnection(state, transport) }
    }

    private fun post(block: (Listener) -> Unit) {
        mainHandler.post {
            for (l in listeners) {
                runCatching { block(l) }
            }
        }
    }

    companion object {
        /** Provisioned LAN public cert, relative to `context.filesDir`. */
        private const val LAN_CERT_FILE = "lan_cert.pem"

        @Volatile private var instance: ApiClient? = null

        fun get(context: Context, settings: Settings): ApiClient =
            instance ?: synchronized(this) {
                instance ?: ApiClient(context, settings).also { instance = it }
            }
    }
}

/**
 * G24 LAN -> USB switch-back: probe + pure decision (the watchdog thread
 * itself lives in [ApiClient], which needs android.*). Pure JVM so unit
 * tests can exercise it directly.
 */
internal object UsbFallback {

    /**
     * Watchdog cadence (ms). Worst-case loss -> authenticated USB recovery =
     * supervisor detect+apply (<= ~5.7 s, CHECK_INTERVAL_SECONDS=5 in
     * agent/usb.py) + watchdog probe (<= 2 s) + probe round-trip (~0.5 s)
     * ~= 8 s <= 10 s gate; measured 6.16 s at 5 s cadence had a lucky
     * watchdog phase, 2 s removes that phase risk.
     */
    const val WATCH_INTERVAL_MS = 2_000L

    /** Authenticated probe budget (ms): pinned TLS handshake + GET + 200. */
    const val PROBE_TIMEOUT_MS = 2_000

    /**
     * AUTHENTICATED USB probe (R4) — the ONLY probe the switch-back watchdog
     * uses: pinned-TLS HTTPS GET /v1/snapshot on the loopback base. True only
     * when the pinned handshake authenticates the agent AND it answers a
     * valid 200 — a bare TCP connect must never trigger the switch-back. The
     * bearer is sent only after that handshake (an impostor without the
     * pinned cert gets nothing); no pin at all is fail-closed (false).
     */
    fun reachable(
        port: Int,
        token: String,
        pinnedPem: ByteArray?,
        host: String = "127.0.0.1",
        timeoutMs: Int = PROBE_TIMEOUT_MS,
    ): Boolean {
        val pin = pinnedPem ?: return false
        return try {
            val conn = URL("https://$host:$port/v1/snapshot")
                .openConnection() as HttpsURLConnection
            try {
                conn.connectTimeout = timeoutMs
                conn.readTimeout = timeoutMs
                conn.requestMethod = "GET"
                conn.sslSocketFactory = LanTls.socketFactory(pin)
                conn.hostnameVerifier = LanTls.hostnameVerifier(host)
                conn.setRequestProperty("Authorization", "Bearer $token")
                conn.responseCode == 200
            } finally {
                conn.disconnect()
            }
        } catch (_: Exception) {
            false
        }
    }

    /** Restart SSE onto USB-first endpoints only while LAN is the active transport. */
    fun shouldSwitchToUsb(transport: Transport, usbReachable: Boolean): Boolean =
        transport == Transport.LAN && usbReachable
}

/**
 * TLS pinning policy for [ApiClient].
 *
 * Trust: exact leaf pin — a server chain is trusted only when it is a
 * single-cert chain (size 1) whose leaf is exactly the provisioned agent
 * certificate (DER byte equality). Appended/longer chains (e.g.
 * `[attacker_leaf, pinned]`) are rejected, so a public pinned cert cannot
 * be replayed inside an attacker-signed chain. The
 * platform trust store is never consulted, no CA chain is built, and
 * expiry is not re-checked: possession of the pinned cert IS the trust
 * decision (ceiling: rotate by re-running Install-Dock with the new cert).
 *
 * Hostname: accepts the exact host provisioned in `settings.serverAddress`
 * and the USB loopback base `127.0.0.1` (case-insensitive, blank LAN host
 * never matches). The agent cert CN is `xperia-ai-dock`, which never equals
 * the IP/hostname the phone dials, so CN/SAN matching is deliberately NOT
 * used — the provisioned cert is the trust anchor. Never a blanket
 * accept-all verifier.
 *
 * Pure JVM (no android.* imports) so unit tests can exercise it directly.
 */
internal object LanTls {

    /** The USB loopback base the client dials (`adb reverse` target). */
    const val LOOPBACK_HOST = "127.0.0.1"

    /** SSLSocketFactory trusting only the certificate in [pinnedPem] (PEM X.509). */
    fun socketFactory(pinnedPem: ByteArray): SSLSocketFactory {
        val pinned = parseCert(pinnedPem)
        val ctx = SSLContext.getInstance("TLS")
        ctx.init(null, arrayOf(trustManager(pinned)), null)
        return ctx.socketFactory
    }

    /** TrustManager accepting only a single-cert chain whose leaf is exactly [pinned]. */
    fun trustManager(pinned: X509Certificate): X509TrustManager =
        object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {
                throw CertificateException("client certificates are not accepted")
            }

            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
                val ok = chain != null && chain.size == 1 &&
                    chain[0].encoded.contentEquals(pinned.encoded)
                if (!ok) {
                    throw CertificateException(
                        "server chain is not exactly the pinned LAN certificate",
                    )
                }
            }

            override fun getAcceptedIssuers(): Array<X509Certificate> = arrayOf(pinned)
        }

    /** Parse a single PEM/DER X.509 certificate; throws on garbage. */
    fun parseCert(pem: ByteArray): X509Certificate =
        CertificateFactory.getInstance("X.509")
            .generateCertificate(ByteArrayInputStream(pem)) as X509Certificate

    /**
     * Hostname verifier: [expectedHost] (the provisioned LAN address) and
     * the USB loopback base [LOOPBACK_HOST]. The pinned cert is the trust
     * anchor, so both bases the client dials are accepted here.
     */
    fun hostnameVerifier(expectedHost: String): HostnameVerifier {
        val expected = expectedHost.trim().lowercase()
        return HostnameVerifier { hostname, _ ->
            val h = hostname?.lowercase()
            h != null && (h == LOOPBACK_HOST ||
                (expected.isNotEmpty() && h == expected))
        }
    }
}

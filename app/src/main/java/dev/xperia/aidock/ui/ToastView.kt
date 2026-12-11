package dev.xperia.aidock.ui

import android.content.Context
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.util.AttributeSet
import android.util.TypedValue
import android.view.Gravity
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import dev.xperia.aidock.data.ApiClient
import dev.xperia.aidock.data.LanTls
import dev.xperia.aidock.data.NewResult
import dev.xperia.aidock.data.OpenResult
import dev.xperia.aidock.data.Session
import dev.xperia.aidock.data.Settings
import java.io.IOException
import java.net.ConnectException
import java.net.HttpURLConnection
import java.net.NoRouteToHostException
import java.net.URL
import java.net.URLEncoder
import java.net.UnknownHostException
import java.util.concurrent.Executors
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLException
import org.json.JSONObject

/**
 * Toast texts and the "Show on PC" / "End on PC" call state machines (pure
 * parts are JVM-tested): one in-flight POST per flow, stale results dropped,
 * offline never dispatches, and nothing retries on its own.
 */

private fun hostLabel(hostName: String?): String =
    hostName?.takeIf { it.isNotBlank() } ?: "DESK-PC"

/** Toast body shown while the open request is in flight (C7 prototype wording). */
fun showingText(project: String, title: String, hostName: String?): String =
    "Showing $project · $title on ${hostLabel(hostName)}"

/** Toast body shown while the end request is in flight. */
fun endingText(project: String, title: String, hostName: String?): String =
    "Ending $project · $title on ${hostLabel(hostName)}"

/** End-success result toast. */
fun endedText(project: String, title: String, hostName: String?): String =
    "Ended $project · $title on ${hostLabel(hostName)}"

/** `POST /v1/sessions/{opaqueId}/end` outcome (contract/v1.md). */
sealed class EndResult {
    /** `ended: true`; [project] is the response's project name (null when absent). */
    data class Ended(val project: String?) : EndResult()

    /** `ended: false` — [message] is the human sentence, [reason] the bounded code. */
    data class NotEnded(val reason: String?, val message: String?) : EndResult()

    /** Transport/HTTP failure; [reason] human-readable and safe to show. */
    data class Failed(val reason: String) : EndResult()
}

/**
 * F5: bounded reason code -> toast sentence, shared by the open and end
 * paths ([project]-parameterized). Null for unknown/blank codes; callers
 * pick their own fallback. A raw reason code never reaches the screen.
 */
fun reasonSentence(project: String, reason: String?): String? = when (reason) {
    "window_gone", "no_process" -> "Couldn't find $project's window on the PC"
    "ambiguous_window" -> "Several windows match - open it on the PC"
    "foreground_denied" -> "Windows blocked bringing the window forward"
    "session_gone" -> "That session has ended"
    "timeout" -> "The PC took too long to answer"
    "host_process" -> "Can't focus this kind of window"
    else -> null
}

/** F5: no failure text may carry a raw "HTTP nnn" code. */
fun safeFailureText(reason: String): String =
    reason.replace(Regex("HTTP (\\d+)")) { "PC error (${it.groupValues[1]})" }

/** Result toast: the wire `message` sentence, then the mapped reason (F5). */
fun endResultText(project: String, title: String, hostName: String?, result: EndResult): String =
    when (result) {
        is EndResult.Ended -> endedText(project, title, hostName)
        is EndResult.NotEnded ->
            result.message?.takeIf { it.isNotBlank() }
                ?: if (result.reason == "desktop_app_session") {
                    "Can't end desktop-app sessions from the dock."
                } else {
                    reasonSentence(project, result.reason) ?: "Couldn't end $project on the PC"
                }
        is EndResult.Failed -> safeFailureText(result.reason)
    }

/**
 * Result toast: "Opened in <windowTitle>", else the mapped reason sentence
 * (F5) — a raw reason code or HTTP status never reaches the screen.
 */
fun openResultText(project: String, result: OpenResult): String = when (result) {
    is OpenResult.Focused ->
        result.windowTitle?.takeIf { it.isNotBlank() }?.let { "Opened in $it" } ?: "Opened"
    is OpenResult.NotFocused ->
        reasonSentence(project, result.reason) ?: "Couldn't open $project on the PC"
    is OpenResult.Failed -> safeFailureText(result.reason)
}

/**
 * Open reasons that mean the session's Claude process is gone, so the PC has
 * nothing to show: the phone offers to start a new session there instead.
 */
val OPEN_NOT_RUNNING_REASONS = setOf("no_process", "window_gone")

/** Result toast for "Start a new session" (C-new): the project started, or the reason. */
fun newResultText(project: String, result: NewResult): String = when (result) {
    is NewResult.Started ->
        "Started a new session in ${result.project?.takeIf { it.isNotBlank() } ?: project}"
    is NewResult.NotStarted -> when (result.reason) {
        "no_folder" -> "That folder is gone on the PC"
        "no_claude" -> "Claude isn't installed on the PC"
        "too_soon" -> "Just started one, wait a moment"
        "session_gone" -> "That session has ended"
        "timeout" -> "The PC took too long to answer"
        else -> "Couldn't start a new session on the PC"
    }
    is NewResult.Failed -> safeFailureText(result.reason)
}

/**
 * Open-call state machine (pure): one dispatch at a time, results for a
 * session the rail has moved on from are dropped, offline never dispatches,
 * and a lost response is never retried automatically (only a fresh tap can).
 */
class OpenCallGate {

    private var sessionId: String? = null
    private var ticket = 0
    private var next = 0

    /** The rail now shows [opaqueId] (null = none); in-flight results go stale. */
    fun bind(opaqueId: String?) {
        if (opaqueId == sessionId) return
        sessionId = opaqueId
        ticket = 0
    }

    /** Token for exactly one dispatch, or 0 when blocked (offline or pending). */
    fun begin(opaqueId: String, offline: Boolean): Int {
        if (offline || ticket != 0) return 0
        sessionId = opaqueId
        next += 1
        ticket = next
        return ticket
    }

    /** True only for the live request of the still-bound session; clears the gate. */
    fun end(token: Int, opaqueId: String): Boolean {
        if (token == 0 || token != ticket || opaqueId != sessionId) return false
        ticket = 0
        return true
    }
}

/**
 * "Show on PC" flow: dispatches one POST per tap through [ApiClient] and
 * sandwiches it in toasts ("Showing …", then the outcome). Hosts call [bind]
 * on every rail bind and [open] on tap.
 */
class OpenOnPc(
    private val api: ApiClient,
    private val toast: ToastView,
) {
    private val gate = OpenCallGate()

    /** The rail now shows [session]; in-flight results for another session are dropped. */
    fun bind(session: Session?) {
        gate.bind(session?.opaqueId)
    }

    /**
     * Tap handler. Blocked while offline or pending; never retries on its own.
     * [onNotRunning] runs (after the toast) when the PC reports the session's
     * Claude process is gone ([OPEN_NOT_RUNNING_REASONS]).
     */
    fun open(
        session: Session?,
        hostName: String?,
        offline: Boolean,
        onNotRunning: (() -> Unit)? = null,
    ) {
        val s = session ?: return
        val ticket = gate.begin(s.opaqueId, offline)
        if (ticket == 0) return
        val project = SessionPresentation.projectFolder(s.project).ifEmpty { "—" }
        val title = SessionPresentation.titleFor(s)
        toast.show(showingText(project, title, hostName))
        api.openSession(s.opaqueId) { result ->
            if (!gate.end(ticket, s.opaqueId)) return@openSession
            toast.show(openResultText(project, result))
            val gone = result is OpenResult.NotFocused && result.reason in OPEN_NOT_RUNNING_REASONS
            if (gone) onNotRunning?.invoke()
        }
    }
}

/**
 * "Start a new session" flow: one `POST /v1/sessions/{opaqueId}/new` per
 * confirm, sandwiched in toasts ("Starting …", then the outcome). Same gate and
 * transport rules as [OpenOnPc]: offline never dispatches, nothing retries.
 */
class NewOnPc(
    private val api: ApiClient,
    private val toast: ToastView,
) {
    private val gate = OpenCallGate()

    /** Confirm handler. Blocked while offline or pending. */
    fun start(session: Session?, hostName: String?, offline: Boolean) {
        val s = session ?: return
        val ticket = gate.begin(s.opaqueId, offline)
        if (ticket == 0) return
        val project = SessionPresentation.projectFolder(s.project).ifEmpty { "—" }
        toast.show("Starting a new session in $project on ${hostLabel(hostName)}")
        api.newSession(s.opaqueId) { result ->
            if (gate.end(ticket, s.opaqueId)) toast.show(newResultText(project, result))
        }
    }
}

/**
 * "End on PC" flow (C9): one `POST /v1/sessions/{opaqueId}/end` per confirm,
 * sandwiched in toasts ("Ending …", then the outcome). On `ended: true` the
 * host removes the tile at once via [onEnded]. Reuses ApiClient's transport
 * policy (USB-first endpoints, same bearer auth, pinned LAN TLS) — its POST
 * helpers are private, so the request mirrors them here. One dispatch at a
 * time via [OpenCallGate]; a lost response is never retried automatically.
 */
class EndOnPc(
    context: Context,
    private val settings: Settings,
    private val toast: ToastView,
    private val onEnded: (Session) -> Unit,
) {
    private val appContext = context.applicationContext
    private val gate = OpenCallGate()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val executor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "aidock-end").apply { isDaemon = true }
    }

    /** The rail now shows [session]; in-flight results for another session are dropped. */
    fun bind(session: Session?) {
        gate.bind(session?.opaqueId)
    }

    /** Confirm handler. Blocked while offline or pending; never retries on its own. */
    fun end(session: Session?, hostName: String?, offline: Boolean) {
        val s = session ?: return
        val ticket = gate.begin(s.opaqueId, offline)
        if (ticket == 0) return
        val project = SessionPresentation.projectFolder(s.project).ifEmpty { "—" }
        val title = SessionPresentation.titleFor(s)
        toast.show(endingText(project, title, hostName))
        executor.execute {
            val result = postEnd(s.opaqueId)
            mainHandler.post {
                if (gate.end(ticket, s.opaqueId)) {
                    toast.show(endResultText(project, title, hostName, result))
                    if (result is EndResult.Ended) onEnded(s)
                }
            }
        }
    }

    private fun postEnd(opaqueId: String): EndResult {
        var failure: EndResult = EndResult.Failed("Couldn't reach the PC")
        var sawAuthError = false
        val path = URLEncoder.encode(opaqueId, "UTF-8").replace("+", "%20")
        for (base in endpoints()) {
            val conn = try {
                openPost("$base/v1/sessions/$path/end").also { applyLanTls(it, base) }
            } catch (e: Exception) {
                if (preSendFailure(e)) continue
                return EndResult.Failed("Couldn't reach the PC")
            }
            try {
                val code = conn.responseCode
                val body = (if (code in 200..299) conn.inputStream else conn.errorStream)
                    ?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
                runCatching { conn.disconnect() }
                val parsed = runCatching { parseEndResult(body) }.getOrNull()
                when {
                    code == 200 && parsed is EndResult.Ended -> return parsed
                    parsed is EndResult.NotEnded -> {
                        failure = parsed
                        continue
                    }
                    code == 401 -> {
                        sawAuthError = true
                        continue
                    }
                    else -> {
                        // F5: unparseable/other codes never surface as "HTTP nnn".
                        failure = EndResult.Failed("PC error ($code)")
                        continue
                    }
                }
            } catch (e: Exception) {
                runCatching { conn.disconnect() }
                // The POST may already have been sent; a lost response is
                // never retried. Only provably-unsent failures fall through.
                if (preSendFailure(e)) continue
                return EndResult.Failed("Couldn't reach the PC")
            }
        }
        return if (sawAuthError) EndResult.Failed("Not authorized") else failure
    }

    private fun parseEndResult(body: String): EndResult {
        val o = JSONObject(body)
        return if (o.optBoolean("ended", false)) {
            EndResult.Ended(o.optString("project").takeIf { it.isNotBlank() })
        } else {
            EndResult.NotEnded(
                o.optString("reason").takeIf { it.isNotBlank() },
                o.optString("message").takeIf { it.isNotBlank() },
            )
        }
    }

    // Mirrors ApiClient's transport helpers (private there): USB-first
    // endpoint order, empty-body POST with bearer auth, pinned LAN TLS.
    // R4: the USB base is HTTPS like ApiClient's — applyLanTls pins BOTH
    // bases before any bytes leave the device; no plain-HTTP fallback.
    private fun endpoints(): List<String> {
        val port = settings.serverPort
        val out = ArrayList<String>(2)
        out.add("https://127.0.0.1:$port")
        val addr = settings.serverAddress
        if (addr.isNotBlank()) out.add("https://$addr:$port")
        return out
    }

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

    private fun applyLanTls(conn: HttpURLConnection, base: String) {
        if (!base.startsWith("https://") || conn !is HttpsURLConnection) return
        val pem = try {
            java.io.File(appContext.filesDir, LAN_CERT_FILE).readBytes()
        } catch (_: Exception) {
            throw IOException("LAN certificate not provisioned ($LAN_CERT_FILE)")
        }
        conn.sslSocketFactory = try {
            LanTls.socketFactory(pem)
        } catch (e: Exception) {
            throw IOException("LAN certificate invalid ($LAN_CERT_FILE)", e)
        }
        conn.hostnameVerifier = LanTls.hostnameVerifier(settings.serverAddress)
    }

    /** Failures where the POST provably never left the device. */
    private fun preSendFailure(e: Throwable): Boolean =
        e is ConnectException || e is NoRouteToHostException ||
            e is UnknownHostException || e is SSLException

    private companion object {
        /** Provisioned LAN public cert, relative to `context.filesDir`. */
        const val LAN_CERT_FILE = "lan_cert.pem"
    }
}

/**
 * Bottom-centred toast bubble (52 dp up, v6 showToast): monitor glyph (16 dp)
 * + 12 dp text on a 6 dp-radius #1B1F26 card with a 1 dp #2E333B border. All
 * text sizes are DIP (the phone runs font_scale 1.15). [show] replaces any
 * visible toast and auto-hides after 2.6 s. Never clickable, so it intercepts
 * no touches.
 */
class ToastView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : FrameLayout(context, attrs) {

    private val label = TextView(context)
    private val hide = Runnable { visibility = GONE }

    init {
        val bubble = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = GradientDrawable().apply {
                cornerRadius = dp(6).toFloat()
                setColor(0xFF1B1F26.toInt())
                setStroke(dp(1), 0xFF2E333B.toInt())
            }
            setPadding(dp(14), dp(9), dp(14), dp(9))
            addView(MonitorIconView(context), LayoutParams(dp(16), dp(16)))
            label.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12f)
            label.setTextColor(Theme.TEXT)
            label.maxLines = 1
            label.ellipsize = android.text.TextUtils.TruncateAt.END
            label.fontFeatureSettings = "tnum"
            addView(label, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                marginStart = dp(10)
            })
        }
        addView(
            bubble,
            LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL)
                .apply { bottomMargin = dp(52) },
        )
        visibility = GONE
    }

    /** Show (or replace) the toast; auto-hides after 2.6 s. */
    fun show(text: String) {
        label.text = text
        visibility = VISIBLE
        removeCallbacks(hide)
        postDelayed(hide, 2_600)
    }

    private fun dp(v: Int): Int = Theme.dp(v, this)
}

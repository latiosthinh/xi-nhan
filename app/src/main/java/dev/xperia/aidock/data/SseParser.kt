package dev.xperia.aidock.data

/** One dispatched SSE frame (event type + data payload). */
data class SseEvent(val event: String, val data: String)

/**
 * Incremental Server-Sent-Events parser for contract/v1.md `/v1/events`:
 * - fields `event:`, `data:`, `id:` (`retry:` and unknown fields ignored)
 * - `:` comment lines ignored (interleaved heartbeats)
 * - dispatch on blank line; multi-line `data:` joined with `'\n'`
 * - `id:` lines update [lastEventId] — the reconnect cursor sent as
 *   `Last-Event-ID` on the next connection
 *
 * Pure JVM — no Android or wall-clock dependency; feed it one line at a time
 * (the HTTP reader already strips line terminators).
 */
class SseParser {

    /** Last non-empty `id:` value seen; null until one arrives. */
    var lastEventId: String? = null
        private set

    private var event = "message"
    private val data = StringBuilder()

    /** Feed one line. Returns a dispatched event on blank-line boundaries, else null. */
    fun feed(rawLine: String): SseEvent? {
        val line = if (rawLine.endsWith("\r")) rawLine.substring(0, rawLine.length - 1) else rawLine
        if (line.isEmpty()) return dispatch()
        if (line.startsWith(":")) return null // comment
        val colon = line.indexOf(':')
        val field: String
        val value: String
        if (colon < 0) {
            field = line
            value = ""
        } else {
            field = line.substring(0, colon)
            value = line.substring(colon + 1).removePrefix(" ") // single leading space stripped
        }
        when (field) {
            "event" -> event = value
            "data" -> {
                if (data.isNotEmpty()) data.append('\n')
                data.append(value)
            }
            "id" -> lastEventId = value.ifEmpty { null }
            // "retry", field-without-colon, unknown fields: ignored per SSE spec
        }
        return null
    }

    private fun dispatch(): SseEvent? {
        // SSE spec: empty data buffer => no dispatch.
        if (data.isEmpty()) {
            event = "message"
            return null
        }
        val ev = SseEvent(event, data.toString())
        data.setLength(0)
        event = "message"
        return ev
    }
}

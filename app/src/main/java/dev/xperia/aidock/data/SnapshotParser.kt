package dev.xperia.aidock.data

import org.json.JSONArray
import org.json.JSONObject

/**
 * Parses /v1/snapshot and SSE payloads per contract/v1.md.
 * Missing vs null is preserved: absent-or-JSON-null string fields become Kotlin null;
 * costUsd null stays null (never coerced to 0).
 */
object SnapshotParser {

    fun parseSnapshot(json: String): Snapshot {
        DebugThreads.assertNotMain("json-parse")
        val o = JSONObject(json)
        // G27: the publish instant is the local tick anchor for `bg` times.
        val observedAtMs = parseRfc3339Ms(o.nullableString("observedAt"))
        val providers = ArrayList<Provider>()
        o.optJSONArray("providers")?.let { arr ->
            for (i in 0 until arr.length()) {
                val p = arr.optJSONObject(i) ?: continue
                providers.add(parseProvider(p, observedAtMs))
            }
        }
        val notifications = ArrayList<NotificationItem>()
        o.optJSONArray("notifications")?.let { arr ->
            for (i in 0 until arr.length()) {
                val n = arr.optJSONObject(i) ?: continue
                notifications.add(parseNotification(n))
            }
        }
        return Snapshot(
            schemaVersion = o.optInt("schemaVersion", 1),
            streamId = o.optString("streamId", ""),
            revision = o.optLong("revision", 0L),
            observedAt = o.optString("observedAt", ""),
            timeZone = o.nullableString("timeZone"),
            hostName = o.nullableString("hostName"),
            lanAddress = o.nullableString("lanAddress"),
            providers = providers,
            counts = o.optJSONObject("counts")?.let { parseCounts(it) } ?: Counts(0, 0, 0),
            petState = PetState.fromWire(o.nullableString("petState")),
            notifications = notifications,
            isDemo = o.optBoolean("demo", false),
            hosts = o.optJSONArray("hosts")?.let { parseHosts(it) },
        )
    }

    /** Hub `hosts[]`; malformed entries are skipped, an empty list stays a list. */
    private fun parseHosts(arr: JSONArray): List<HostInfo> {
        val out = ArrayList<HostInfo>(arr.length())
        for (i in 0 until arr.length()) {
            val h = arr.optJSONObject(i) ?: continue
            val name = h.nullableString("name")?.takeIf { it.isNotEmpty() } ?: continue
            out.add(HostInfo(name = name, online = h.optBoolean("online", false), lastSeen = h.nullableString("lastSeen")))
        }
        return out
    }

    fun parseNotification(json: String): NotificationItem = parseNotification(JSONObject(json))

    private fun parseNotification(o: JSONObject): NotificationItem = NotificationItem(
        id = o.optString("id", ""),
        providerId = o.optString("providerId", ""),
        sessionId = o.optString("sessionId", ""),
        project = o.optString("project", ""),
        kind = NotificationKind.fromWire(o.nullableString("kind")),
        occurredAt = o.optString("occurredAt", ""),
        activity = o.nullableString("activity"),
        host = o.nullableString("host"),
    )

    private fun parseProvider(o: JSONObject, observedAtMs: Long?): Provider = Provider(
        id = o.optString("id", ""),
        displayName = o.optString("displayName", ""),
        logoKey = o.optString("logoKey", ""),
        petKey = o.optString("petKey", ""),
        sources = o.optJSONArray("sources")?.let { parseSources(it) } ?: emptyList(),
        limits = o.optJSONArray("limits")?.let { parseLimits(it) } ?: emptyList(),
        totals = o.optJSONObject("totals")?.let { parseTotals(it) }
            ?: Totals(emptyBucket(), emptyBucket()),
        todayByModel = o.optJSONArray("todayByModel")?.let { parseTodayByModel(it) } ?: emptyList(),
        sessions = o.optJSONArray("sessions")?.let { parseSessions(it, observedAtMs) } ?: emptyList(),
        sessionTotal = if (o.has("sessionTotal") && !o.isNull("sessionTotal")) o.optInt("sessionTotal") else null,
        planLabel = o.nullableString("planLabel"),
        state = ProviderState.fromWire(o.nullableString("state")),
        petState = o.nullableString("petState")?.let { PetState.fromWire(it) },
        counts = o.optJSONObject("counts")?.let { parseCounts(it) } ?: Counts(0, 0, 0),
    )

    private fun parseSources(arr: JSONArray): List<Source> {
        val out = ArrayList<Source>(arr.length())
        for (i in 0 until arr.length()) {
            val s = arr.optJSONObject(i) ?: continue
            val f = s.optJSONObject("freshness")
            out.add(
                Source(
                    id = s.optString("id", ""),
                    label = s.optString("label", ""),
                    freshness = Freshness(
                        lastSuccessAt = f?.nullableString("lastSuccessAt"),
                        lastAttemptAt = f?.nullableString("lastAttemptAt"),
                        stale = f?.optBoolean("stale", false) ?: false,
                        error = f?.nullableString("error"),
                        errorKind = f?.nullableString("errorKind")?.let(::normalizeErrorKind),
                        retryAfterSeconds = f?.nullableDouble("retryAfterSeconds")?.takeIf { !it.isNaN() },
                    ),
                ),
            )
        }
        return out
    }

    private fun parseLimits(arr: JSONArray): List<LimitWindow> {
        val out = ArrayList<LimitWindow>(arr.length())
        for (i in 0 until arr.length()) {
            val l = arr.optJSONObject(i) ?: continue
            out.add(
                LimitWindow(
                    kind = LimitKind.fromWire(l.nullableString("kind")),
                    usedPercent = l.optDouble("usedPercent", 0.0),
                    resetsAt = l.nullableString("resetsAt"),
                    label = l.optString("label", ""),
                    windowSeconds = l.nullableDouble("windowSeconds"),
                    elapsedPercent = l.nullableDouble("elapsedPercent"),
                ),
            )
        }
        return out
    }

    private fun parseTotals(o: JSONObject): Totals = Totals(
        today = o.optJSONObject("today")?.let { parseBucket(it) } ?: emptyBucket(),
        sevenDay = o.optJSONObject("sevenDay")?.let { parseBucket(it) } ?: emptyBucket(),
        dayCosts = parseDayCosts(o),
    )

    /** `totals.dayCosts`: numbers or JSON nulls (oldest first, today last); absent -> null. */
    private fun parseDayCosts(o: JSONObject): List<Double?>? {
        val arr = o.optJSONArray("dayCosts") ?: return null
        return (0 until arr.length()).map { i -> if (arr.isNull(i)) null else arr.optDouble(i) }
    }

    private fun parseBucket(o: JSONObject): Bucket = Bucket(
        inputTokens = o.optLong("inputTokens", 0L),
        cacheReadTokens = o.optLong("cacheReadTokens", 0L),
        cacheWriteTokens = o.optLong("cacheWriteTokens", 0L),
        outputTokens = o.optLong("outputTokens", 0L),
        costUsd = if (o.has("costUsd") && !o.isNull("costUsd")) o.optDouble("costUsd") else null,
    )

    private fun emptyBucket() = Bucket(0, 0, 0, 0, null)

    private fun parseTodayByModel(arr: JSONArray): List<ModelUsage> {
        val out = ArrayList<ModelUsage>(arr.length())
        for (i in 0 until arr.length()) {
            val m = arr.optJSONObject(i) ?: continue
            out.add(
                ModelUsage(
                    model = m.optString("model", ""),
                    bucket = m.optJSONObject("bucket")?.let { parseBucket(it) } ?: emptyBucket(),
                ),
            )
        }
        return out
    }

    private fun parseSessions(arr: JSONArray, observedAtMs: Long?): List<Session> {
        val out = ArrayList<Session>(arr.length())
        for (i in 0 until arr.length()) {
            val s = arr.optJSONObject(i) ?: continue
            out.add(
                Session(
                    opaqueId = s.optString("opaqueId", ""),
                    project = s.optString("project", ""),
                    state = SessionState.fromWire(s.nullableString("state")),
                    lastActivity = s.optString("lastActivity", ""),
                    model = s.nullableString("model"),
                    tokens = if (s.has("tokens") && !s.isNull("tokens")) s.optLong("tokens") else null,
                    tool = s.nullableString("tool"),
                    activity = s.nullableString("activity"),
                    title = s.nullableString("title"),
                    lastActivityAt = s.nullableString("lastActivityAt"),
                    startedAt = s.nullableString("startedAt"),
                    turnStartedAt = s.nullableString("turnStartedAt"),
                    lastTurnDurationSeconds = s.nullableDouble("lastTurnDurationSeconds"),
                    contextUsedTokens = s.nullableLong("contextUsedTokens"),
                    contextSizeTokens = s.nullableLong("contextSizeTokens"),
                    costUsd = s.nullableDouble("costUsd"),
                    bg = s.optJSONObject("bg")?.let { parseBg(it, observedAtMs) },
                    host = s.nullableString("host"),
                ),
            )
        }
        return out
    }

    /** G27 `sessions[].bg`: defensive — missing/bad fields never crash. */
    private fun parseBg(o: JSONObject, observedAtMs: Long?): BgInfo {
        val tasks = ArrayList<BgTask>()
        o.optJSONArray("tasks")?.let { arr ->
            for (i in 0 until arr.length()) {
                val t = arr.optJSONObject(i) ?: continue
                tasks.add(
                    BgTask(
                        title = t.optString("title", ""),
                        kind = BgKind.fromWire(t.nullableString("kind")),
                        elapsedS = t.optLong("elapsedS", 0L).coerceAtLeast(0L),
                        expiresInS = t.nullableLong("expiresInS")?.coerceAtLeast(0L),
                    ),
                )
            }
        }
        val agents = ArrayList<BgAgent>()
        o.optJSONArray("agents")?.let { arr ->
            for (i in 0 until arr.length()) {
                val a = arr.optJSONObject(i) ?: continue
                agents.add(
                    BgAgent(
                        title = a.optString("title", ""),
                        model = a.nullableString("model"),
                        elapsedS = a.optLong("elapsedS", 0L).coerceAtLeast(0L),
                    ),
                )
            }
        }
        return BgInfo(tasks, agents, observedAtMs)
    }

    /** RFC3339 UTC (Z or offset) -> epoch ms; anything else -> null (no anchor). */
    private fun parseRfc3339Ms(s: String?): Long? {
        if (s.isNullOrEmpty()) return null
        return try {
            java.time.Instant.parse(s).toEpochMilli()
        } catch (_: java.time.format.DateTimeParseException) {
            try {
                java.time.OffsetDateTime.parse(s).toInstant().toEpochMilli()
            } catch (_: java.time.format.DateTimeParseException) {
                null
            }
        }
    }

    private fun parseCounts(o: JSONObject): Counts = Counts(
        running = o.optInt("running", 0),
        waiting = o.optInt("waiting", 0),
        idle = o.optInt("idle", 0),
    )

    /** Absent or JSON null -> null; otherwise the string. */
    private fun JSONObject.nullableString(key: String): String? =
        if (has(key) && !isNull(key)) optString(key) else null

    private val KNOWN_ERROR_KINDS = setOf("sign_in_expired", "rate_limited", "network", "unknown")

    /** Known kind -> canonical form; unrecognized string -> "unknown" (tolerant). */
    private fun normalizeErrorKind(raw: String): String =
        raw.trim().lowercase().takeIf { it in KNOWN_ERROR_KINDS } ?: "unknown"

    /** Absent or JSON null -> null; otherwise the number. */
    private fun JSONObject.nullableDouble(key: String): Double? =
        if (has(key) && !isNull(key)) optDouble(key) else null

    /** Absent or JSON null -> null; otherwise the number. */
    private fun JSONObject.nullableLong(key: String): Long? =
        if (has(key) && !isNull(key)) optLong(key) else null
}

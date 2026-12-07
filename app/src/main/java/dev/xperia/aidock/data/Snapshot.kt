package dev.xperia.aidock.data

/** Wire models for contract v1 (contract/v1.md). Unknown JSON fields are ignored. */

enum class PetState {
    IDLE, WORKING, WAITING, DONE, SLEEPING, WORRIED;

    companion object {
        fun fromWire(v: String?): PetState =
            entries.firstOrNull { it.name.equals(v, ignoreCase = true) } ?: IDLE
    }
}

enum class ProviderState {
    OK, NO_DATA;

    companion object {
        fun fromWire(v: String?): ProviderState =
            entries.firstOrNull { it.name.equals(v, ignoreCase = true) } ?: OK
    }
}

enum class SessionState {
    WORKING, WAITING, BACKGROUND, IDLE, DONE;

    companion object {
        fun fromWire(v: String?): SessionState =
            entries.firstOrNull { it.name.equals(v, ignoreCase = true) } ?: IDLE
    }
}

enum class LimitKind {
    FIVE_HOUR, WEEKLY, MODEL_WEEKLY;

    companion object {
        fun fromWire(v: String?): LimitKind = when (v) {
            "five_hour" -> FIVE_HOUR
            "weekly" -> WEEKLY
            "model_weekly" -> MODEL_WEEKLY
            else -> FIVE_HOUR
        }
    }
}

enum class NotificationKind {
    WAITING, FINISHED;

    companion object {
        fun fromWire(v: String?): NotificationKind =
            entries.firstOrNull { it.name.equals(v, ignoreCase = true) } ?: WAITING
    }
}

/** Missing source vs zero: lastSuccessAt null = never produced data. */
data class Freshness(
    val lastSuccessAt: String?,
    val lastAttemptAt: String?,
    val stale: Boolean,
    val error: String?,
    /**
     * Machine-readable failure kind (contract v1): `sign_in_expired` |
     * `rate_limited` | `network` | `unknown`. Absent/null = no error kind
     * (old agents); unrecognized wire strings normalize to `unknown`.
     */
    val errorKind: String? = null,
    /** Retry delay when rate limited; null = unknown/absent. */
    val retryAfterSeconds: Double? = null,
)

data class Source(
    val id: String,
    val label: String,
    val freshness: Freshness,
)

data class LimitWindow(
    val kind: LimitKind,
    val usedPercent: Double,
    /** null = unknown reset time. */
    val resetsAt: String?,
    val label: String,
    /** null = unknown window duration. */
    val windowSeconds: Double? = null,
    /** null = unknown progress through the window. */
    val elapsedPercent: Double? = null,
)

/** costUsd null = unpriced (not $0.00). */
data class Bucket(
    val inputTokens: Long,
    val cacheReadTokens: Long,
    val cacheWriteTokens: Long,
    val outputTokens: Long,
    val costUsd: Double?,
) {
    val totalTokens: Long
        get() = inputTokens + cacheReadTokens + cacheWriteTokens + outputTokens
}

data class Totals(
    val today: Bucket,
    val sevenDay: Bucket,
    /**
     * Wire `totals.dayCosts`: 7 per-day costs, oldest first, today last.
     * Null entry = unpriced day; absent/null field = old agent (no series).
     */
    val dayCosts: List<Double?>? = null,
)

data class ModelUsage(
    val model: String,
    val bucket: Bucket,
)

/**
 * G27 background work kind. Unknown wire strings normalize to [SHELL]
 * (defensive; the wire only sends `shell` | `monitor`).
 */
enum class BgKind {
    SHELL, MONITOR;

    companion object {
        fun fromWire(v: String?): BgKind =
            entries.firstOrNull { it.name.equals(v, ignoreCase = true) } ?: SHELL
    }
}

/** One running background shell/monitor. `expiresInS` is monitors only. */
data class BgTask(
    val title: String,
    val kind: BgKind,
    /** Seconds since the item started, at publish time. */
    val elapsedS: Long,
    /** Seconds until a monitor expires, at publish time; null = shell/unknown. */
    val expiresInS: Long? = null,
)

/** One running subagent. `model` null = unknown. */
data class BgAgent(
    val title: String,
    val model: String?,
    /** Seconds since the subagent started, at publish time. */
    val elapsedS: Long,
)

/**
 * G27 running background work for one session (running items only on the
 * wire). [observedAtMs] is the snapshot's publish instant (agent clock,
 * `observedAt`) — the local tick anchor: an item started at
 * `observedAtMs - elapsedS * 1000` and a monitor expires at
 * `observedAtMs + expiresInS * 1000`, so the phone needs no clock sync.
 * Null when `observedAt` is missing/unparseable (wire values render frozen).
 */
data class BgInfo(
    val tasks: List<BgTask>,
    val agents: List<BgAgent>,
    val observedAtMs: Long? = null,
)

data class Session(
    val opaqueId: String,
    val project: String,
    val state: SessionState,
    /** Legacy field; prefer [lastActivityAt]. */
    val lastActivity: String,
    val model: String?,
    /** null = unknown (not zero). */
    val tokens: Long?,
    /** Current tool name; null when idle/no tool. */
    val tool: String? = null,
    /** Human-readable current activity, e.g. "Bash: gradlew assembleDebug". */
    val activity: String? = null,
    /** Session title from the transcript; null on old agents (display falls back). */
    val title: String? = null,
    val lastActivityAt: String? = null,
    val startedAt: String? = null,
    /** null = no active turn. */
    val turnStartedAt: String? = null,
    /** null = not measured. */
    val lastTurnDurationSeconds: Double? = null,
    val contextUsedTokens: Long? = null,
    val contextSizeTokens: Long? = null,
    /** null = unpriced (not zero). */
    val costUsd: Double? = null,
    /** G27: running background work; null/absent = nothing running (old agents). */
    val bg: BgInfo? = null,
    /** PC that runs this session (hub view); null = single PC / old agent. */
    val host: String? = null,
)

data class Counts(
    val running: Int,
    val waiting: Int,
    val idle: Int,
)

data class NotificationItem(
    val id: String,
    val providerId: String,
    val sessionId: String,
    val project: String,
    val kind: NotificationKind,
    val occurredAt: String,
    /** Activity captured at transition time; null = not captured. */
    val activity: String? = null,
    /** PC that emitted it (hub view, contract v1); null = single PC. */
    val host: String? = null,
)

/**
 * One PC in a hub snapshot (`hosts[]`, contract v1). The hub's own PC is
 * first. [online] false = its last good data is older than 30 s (its sessions
 * are not in the snapshot). [lastSeen] = its last good observedAt, null = never.
 */
data class HostInfo(
    val name: String,
    val online: Boolean,
    val lastSeen: String? = null,
)

data class Provider(
    val id: String,
    val displayName: String,
    val logoKey: String,
    val petKey: String,
    val sources: List<Source>,
    val limits: List<LimitWindow>,
    val totals: Totals,
    val todayByModel: List<ModelUsage>,
    val sessions: List<Session>,
    /** Total eligible sessions before truncation of [sessions]; null = absent. */
    val sessionTotal: Int? = null,
    /** Observed plan label (e.g. "Max"); null = plan not observed. */
    val planLabel: String? = null,
    val state: ProviderState,
    /** Optional per-provider pet state (present in example payload, additive). */
    val petState: PetState?,
    val counts: Counts,
)

data class Snapshot(
    val schemaVersion: Int,
    val streamId: String,
    val revision: Long,
    val observedAt: String,
    val timeZone: String?,
    /** PC's short display name (e.g. "STUDIO-PC"). */
    val hostName: String? = null,
    /** PC's LAN IPv4 (G24 DHCP); null/absent = undetectable on the agent. */
    val lanAddress: String? = null,
    val providers: List<Provider>,
    val counts: Counts,
    val petState: PetState,
    val notifications: List<NotificationItem>,
    /** Demo-mode payload ("demo": true): synthetic, never cached (G25.2). */
    val isDemo: Boolean = false,
    /** Hub view: every PC (hub first). null = absent (single PC). */
    val hosts: List<HostInfo>? = null,
) {
    /** More than one PC in view: sessions group by host and show host captions. */
    val isMultiHost: Boolean get() = (hosts?.size ?: 0) > 1
}

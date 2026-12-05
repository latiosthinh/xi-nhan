package dev.xperia.aidock.ui

import dev.xperia.aidock.data.NotificationItem
import dev.xperia.aidock.data.NotificationKind
import dev.xperia.aidock.data.Session
import java.time.ZoneId

object ScreenStates {

    const val OFFLINE_LABEL = "Offline"

    fun offlineDetail(
        lastGoodAgeMs: Long,
        nowMs: Long,
        zone: ZoneId = ZoneId.systemDefault(),
    ): String = "data from ${Format.hhmm(nowMs - lastGoodAgeMs, zone)} · reconnecting"

    enum class EmptyState(val title: String, val hint: String) {
        NOT_CONNECTED("Not connected", "Pairing token missing. Run Install-Dock on the PC."),
        WAITING_FOR_PC("Waiting for DESK-PC", "Start the dock agent on the PC."),
        NO_SESSIONS("No Claude sessions yet", "Start Claude Code on the PC."),
        NONE("", ""),
    }

    /**
     * G25.3: the snapshot being rendered holds sessions — capped list
     * non-empty OR `sessionTotal > 0` (a non-null `sessionTotal` of 0 with a
     * non-empty list still counts; so does `sessionTotal > 0` with an empty
     * capped list).
     */
    fun hasSessions(sessions: List<Session>, sessionTotal: Int?): Boolean =
        sessions.isNotEmpty() || (sessionTotal ?: 0) > 0

    /**
     * The `hasSessions` flag must be computed via [hasSessions] (list
     * non-empty OR sessionTotal > 0) for the snapshot being rendered. Offline
     * with a cache keeps the last-good tiles (dimmed + offlineDetail) and
     * never falls back to NO_SESSIONS.
     */
    fun emptyState(
        hasToken: Boolean,
        reachable: Boolean,
        hasCache: Boolean,
        hasSessions: Boolean,
    ): EmptyState = when {
        !hasToken -> EmptyState.NOT_CONNECTED
        !reachable && !hasCache -> EmptyState.WAITING_FOR_PC
        // G25.3: last-good tiles stay mounted while offline — never NO_SESSIONS
        // off the live wire, whatever the hasSessions flag computed.
        !reachable -> EmptyState.NONE
        !hasSessions -> EmptyState.NO_SESSIONS
        else -> EmptyState.NONE
    }

    fun bannerTitle(n: NotificationItem): String = when (n.kind) {
        NotificationKind.WAITING -> "${n.project} needs your approval"
        NotificationKind.FINISHED -> "${n.project} finished"
    }

    fun bannerDetail(n: NotificationItem): String = n.activity.orEmpty()

    fun bannerAnimation(kind: NotificationKind): String = when (kind) {
        NotificationKind.WAITING -> "clawd-notification"
        NotificationKind.FINISHED -> "clawd-happy"
    }

    fun shouldAnnounce(isHistorical: Boolean): Boolean = !isHistorical
}

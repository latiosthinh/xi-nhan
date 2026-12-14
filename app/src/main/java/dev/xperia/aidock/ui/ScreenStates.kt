package dev.xperia.aidock.ui

import dev.xperia.aidock.data.NotificationItem
import dev.xperia.aidock.data.NotificationKind
import dev.xperia.aidock.data.Session
import java.time.ZoneId

object ScreenStates {

    val OFFLINE_LABEL: String get() = I18n.t.offline

    fun offlineDetail(
        lastGoodAgeMs: Long,
        nowMs: Long,
        zone: ZoneId = ZoneId.systemDefault(),
    ): String = I18n.t.offlineDetail(Format.hhmm(nowMs - lastGoodAgeMs, zone))

    enum class EmptyState {
        NOT_CONNECTED,
        WAITING_FOR_PC,
        NO_SESSIONS,
        NONE,
        ;

        val title: String
            get() = when (this) {
                NOT_CONNECTED -> I18n.t.notConnectedTitle
                WAITING_FOR_PC -> I18n.t.waitingForPcTitle("DESK-PC")
                NO_SESSIONS -> I18n.t.noSessionsTitle
                NONE -> ""
            }

        val hint: String
            get() = when (this) {
                NOT_CONNECTED -> I18n.t.notConnectedHint
                WAITING_FOR_PC -> I18n.t.waitingForPcHint
                NO_SESSIONS -> I18n.t.noSessionsHint
                NONE -> ""
            }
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
        NotificationKind.WAITING -> I18n.t.bannerNeedsYou(n.project)
        NotificationKind.FINISHED -> I18n.t.bannerFinished(n.project)
    }

    fun bannerDetail(n: NotificationItem): String = n.activity.orEmpty()

    fun bannerAnimation(kind: NotificationKind): String = when (kind) {
        NotificationKind.WAITING -> "clawd-notification"
        NotificationKind.FINISHED -> "clawd-happy"
    }

    fun shouldAnnounce(isHistorical: Boolean): Boolean = !isHistorical
}

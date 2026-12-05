package dev.xperia.aidock.data

/**
 * Bounded in-app notification history (last [cap], newest first), deduped by
 * [NotificationItem.id]. Seeded from snapshot `notifications` (bounded list)
 * and appended from SSE `notification` events.
 */
class NotificationHistory(private val cap: Int = 50) {

    private val items = ArrayList<NotificationItem>(cap)

    @Synchronized
    fun seed(fromSnapshot: List<NotificationItem>) {
        for (n in fromSnapshot) addLocked(n)
        trimLocked()
    }

    @Synchronized
    fun add(n: NotificationItem) {
        addLocked(n)
        trimLocked()
    }

    /** Newest-first copy for rendering. */
    @Synchronized
    fun list(): List<NotificationItem> = ArrayList(items)

    private fun addLocked(n: NotificationItem) {
        if (n.id.isEmpty()) return
        items.removeAll { it.id == n.id }
        items.add(0, n)
    }

    private fun trimLocked() {
        while (items.size > cap) items.removeAt(items.size - 1)
    }
}

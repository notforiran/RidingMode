package com.ridemode.app.notifications

data class IncomingNotifMeta(
    val key: String,
    val packageName: String,
    val isOngoing: Boolean,
    val isGroupSummary: Boolean,
    val textHash: Int,
    val postedAtMs: Long,
)

/**
 * Pure-Kotlin notification filter + deduplicator. Never stores or logs notification text.
 */
class NotificationFilter(
    private val ownPackage: String,
    private val dedupeWindowMs: Long = 60_000L,
) {
    private val seen = LinkedHashMap<String, Long>() // "key|hash" -> timestamp

    @Synchronized
    fun shouldAccept(meta: IncomingNotifMeta, selectedPackages: Set<String>, nowMs: Long): Boolean {
        if (meta.packageName == ownPackage) return false
        if (!selectedPackages.contains(meta.packageName)) return false
        if (meta.isOngoing || meta.isGroupSummary) return false

        prune(nowMs)
        val dedupeKey = "${meta.key}|${meta.textHash}"
        val prev = seen[dedupeKey]
        if (prev != null && (nowMs - prev) < dedupeWindowMs) return false
        seen[dedupeKey] = nowMs
        return true
    }

    @Synchronized
    fun clear() {
        seen.clear()
    }

    private fun prune(nowMs: Long) {
        val it = seen.entries.iterator()
        while (it.hasNext()) {
            val entry = it.next()
            if ((nowMs - entry.value) >= dedupeWindowMs) it.remove()
        }
    }
}

data class QueuedNotificationSpeech(
    val spokenText: String,
    val enqueuedAtMs: Long,
)

/**
 * Bounded hold queue for notifications that arrive while the rider is in a call,
 * in a response window, or speaking a command. Max [maxItems], max age [maxAgeMs] (2 min).
 */
class NotificationHoldQueue(
    private val maxItems: Int = 5,
    private val maxAgeMs: Long = 120_000L,
) {
    private val items = ArrayDeque<QueuedNotificationSpeech>(maxItems)

    @Synchronized
    fun enqueue(spokenText: String, nowMs: Long): Int {
        pruneExpiredLocked(nowMs)
        var dropped = 0
        while (items.size >= maxItems) {
            items.removeFirst()
            dropped++
        }
        items.addLast(QueuedNotificationSpeech(spokenText, nowMs))
        return dropped
    }

    @Synchronized
    fun drainReady(nowMs: Long): List<String> {
        pruneExpiredLocked(nowMs)
        val out = items.map { it.spokenText }
        items.clear()
        return out
    }

    @Synchronized
    fun clear() {
        items.clear()
    }

    @Synchronized
    fun size(): Int = items.size

    private fun pruneExpiredLocked(nowMs: Long) {
        while (items.isNotEmpty() && (nowMs - items.first().enqueuedAtMs) > maxAgeMs) {
            items.removeFirst()
        }
    }
}

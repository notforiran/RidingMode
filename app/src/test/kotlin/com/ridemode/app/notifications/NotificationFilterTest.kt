package com.ridemode.app.notifications

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NotificationFilterTest {

    @Test
    fun `filter rejects own app, unselected, ongoing, group summary, and duplicates`() {
        val filter = NotificationFilter(ownPackage = "com.ridemode.app", dedupeWindowMs = 60_000L)
        val selected = setOf("org.telegram.messenger")

        assertFalse(filter.shouldAccept(IncomingNotifMeta("1", "com.ridemode.app", false, false, 10, 1000L), selected, 1000L))
        assertFalse(filter.shouldAccept(IncomingNotifMeta("2", "com.other.app", false, false, 10, 1000L), selected, 1000L))
        assertFalse(filter.shouldAccept(IncomingNotifMeta("3", "org.telegram.messenger", true, false, 10, 1000L), selected, 1000L))
        assertFalse(filter.shouldAccept(IncomingNotifMeta("4", "org.telegram.messenger", false, true, 10, 1000L), selected, 1000L))

        assertTrue(filter.shouldAccept(IncomingNotifMeta("5", "org.telegram.messenger", false, false, 42, 1000L), selected, 1000L))
        // Duplicate within 60s rejected
        assertFalse(filter.shouldAccept(IncomingNotifMeta("5", "org.telegram.messenger", false, false, 42, 2000L), selected, 2000L))
        // Allowed after dedupe window
        assertTrue(filter.shouldAccept(IncomingNotifMeta("5", "org.telegram.messenger", false, false, 42, 65_000L), selected, 65_000L))
    }

    @Test
    fun `hold queue caps at maxItems and expires old entries`() {
        val q = NotificationHoldQueue(maxItems = 3, maxAgeMs = 120_000L)
        assertEquals(0, q.enqueue("m1", 1_000L))
        assertEquals(0, q.enqueue("m2", 2_000L))
        assertEquals(0, q.enqueue("m3", 3_000L))
        assertEquals(1, q.enqueue("m4", 100_000L)) // drops m1

        val drained = q.drainReady(nowMs = 122_500L) // m2 (2000) is > 120s old, m3 & m4 remain
        assertEquals(listOf("m3", "m4"), drained)
        assertEquals(0, q.size())
    }
}

package com.ridemode.app.diagnostics

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import kotlin.io.path.createTempDirectory

class DiagFileStoreTest {

    @Test
    fun `rotating file store persists state events and caps size`() {
        val dir = createTempDirectory("diag_test").toFile()
        try {
            val file = File(dir, "diag_ring.log")
            val store = DiagFileStore(file, maxEvents = 3)
            store.record(DiagEvent(1L, Subsystem.STATE, DiagCode.STATE_STARTING))
            store.record(DiagEvent(2L, Subsystem.STATE, DiagCode.STATE_LISTENING))
            store.record(DiagEvent(3L, Subsystem.STATE, DiagCode.STATE_IN_CALL))
            store.record(DiagEvent(4L, Subsystem.STATE, DiagCode.STATE_OFF))

            val loaded = DiagFileStore(file, maxEvents = 3).loadExisting()
            assertEquals(3, loaded.size)
            assertEquals(DiagCode.STATE_LISTENING, loaded[0].code)
            assertEquals(DiagCode.STATE_OFF, loaded[2].code)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `file store drops routine ping and bw spam while persisting abnormal rtt and drops`() {
        val dir = createTempDirectory("diag_compact").toFile()
        try {
            val file = File(dir, "diag_ring.log")
            val store = DiagFileStore(file, maxEvents = 20)
            store.record(DiagEvent(1L, Subsystem.INTERCOM, DiagCode.INTERCOM_SESSION_START))
            repeat(10) { i ->
                store.record(DiagEvent(10L + i, Subsystem.INTERCOM, DiagCode.INTERCOM_PING_RTT, Outcome.OK, 40L))
            }
            store.record(DiagEvent(25L, Subsystem.INTERCOM, DiagCode.INTERCOM_BW_CHANGED, Outcome.OK, 1L))
            store.record(DiagEvent(30L, Subsystem.INTERCOM, DiagCode.INTERCOM_PING_RTT, Outcome.OK, 600L))
            store.record(DiagEvent(31L, Subsystem.INTERCOM, DiagCode.INTERCOM_DROP_REASON, Outcome.REJECTED, 1L))

            val loaded = DiagFileStore(file, maxEvents = 20).loadExisting()
            assertEquals(3, loaded.size)
            assertTrue(loaded.any { it.code == DiagCode.INTERCOM_SESSION_START })
            assertTrue(loaded.any { it.code == DiagCode.INTERCOM_PING_RTT && it.latencyMs == 600L })
            assertTrue(loaded.any { it.code == DiagCode.INTERCOM_DROP_REASON && it.latencyMs == 1L })
        } finally {
            dir.deleteRecursively()
        }
    }
}

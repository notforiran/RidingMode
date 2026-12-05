package com.ridemode.app.diagnostics

import org.junit.Assert.assertEquals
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
}

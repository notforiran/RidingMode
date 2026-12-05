package com.ridemode.app.diagnostics

import com.ridemode.app.core.guarded
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DiagnosticsTest {
    private fun ev(t: Long, code: DiagCode = DiagCode.APP_CREATED, lat: Long? = null) =
        DiagEvent(t, Subsystem.APP, code, Outcome.OK, lat)

    @Test fun ring_keeps_only_most_recent_events() {
        val b = DiagBuffer(3)
        (1L..5L).forEach { b.record(ev(it)) }
        assertEquals(listOf(3L, 4L, 5L), b.snapshot().map { it.timeMs })
    }

    @Test fun encode_decode_round_trip() {
        val e = DiagEvent(123, Subsystem.PHONE, DiagCode.STATE_IN_CALL, Outcome.REJECTED, 42)
        assertEquals(e, DiagLine.decode(DiagLine.encode(e)))
        val n = ev(7)
        assertEquals(n, DiagLine.decode(DiagLine.encode(n)))
    }

    @Test fun decode_rejects_malformed_or_torn_lines() {
        listOf("", "1|APP", "x|APP|APP_CREATED|OK|", "1|NOPE|APP_CREATED|OK|", "1|APP|APP_CREATED|OK|zz",
            "1|APP|APP_CREATED|OK|1|extra").forEach { assertNull(it, DiagLine.decode(it)) }
    }

    @Test fun report_has_one_line_per_event_and_only_enum_text() {
        val b = DiagBuffer(10)
        b.record(ev(1)); b.record(ev(2, DiagCode.STATE_OFF))
        val lines = b.report().lines()
        assertEquals(2, lines.size)
        assertTrue(lines.all { l -> l.matches(Regex("""\d+\|[A-Z_]+\|[A-Z_]+\|[A-Z_]+\|\d*""")) })
    }

    @Test fun tee_sink_survives_a_failing_sink() {
        val b = DiagBuffer(5)
        TeeSink(DiagSink { throw IllegalStateException() }, b).record(ev(1))
        assertEquals(1, b.snapshot().size)
    }

    @Test fun guarded_records_enumerated_error_and_returns_failure_without_message() {
        val b = DiagBuffer(5)
        val r = guarded(b, Subsystem.PHONE, DiagCode.EFFECT_START_SERVICE, now = { 9 }) {
            throw IllegalStateException("secret contact name")
        }
        assertTrue(r.isFailure)
        val e = b.snapshot().single()
        assertEquals(DiagEvent(9, Subsystem.PHONE, DiagCode.EFFECT_START_SERVICE, Outcome.ERROR), e)
        assertTrue(!b.report().contains("secret"))
    }

    @Test fun guarded_success_records_nothing() {
        val b = DiagBuffer(5)
        assertEquals(5, guarded(b, Subsystem.APP, DiagCode.APP_CREATED) { 5 }.getOrThrow())
        assertTrue(b.snapshot().isEmpty())
    }

    @Test fun guarded_rethrows_cancellation() {
        val b = DiagBuffer(5)
        var thrown = false
        try {
            guarded(b, Subsystem.APP, DiagCode.APP_CREATED) { throw kotlin.coroutines.cancellation.CancellationException() }
        } catch (_: kotlin.coroutines.cancellation.CancellationException) { thrown = true }
        assertTrue(thrown)
        assertTrue(b.snapshot().isEmpty())
    }
}

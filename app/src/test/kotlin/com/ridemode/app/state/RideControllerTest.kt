package com.ridemode.app.state

import com.ridemode.app.diagnostics.DiagBuffer
import com.ridemode.app.diagnostics.DiagCode
import com.ridemode.app.diagnostics.Outcome
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RideControllerTest {
    private val effects = mutableListOf<RideEffect>()
    private val diag = DiagBuffer(100)
    private var clock = 0L
    private fun controller(handler: RideEffectHandler = RideEffectHandler { effects += it }) =
        RideController(handler, diag) { ++clock }

    @Test fun starts_off_and_records_state_changes_only_when_state_changes() {
        val c = controller()
        assertEquals(RideState.Off, c.state.value)
        c.dispatch(RideEvent.WindowClosed) // ignored in Off
        assertTrue(diag.snapshot().isEmpty())
        c.dispatch(RideEvent.UiStart(true, true))
        assertEquals(RideState.Starting, c.state.value)
        assertEquals(listOf(DiagCode.STATE_STARTING), diag.snapshot().map { it.code })
        assertEquals(listOf<RideEffect>(RideEffect.StartService), effects)
    }

    @Test fun full_session_lifecycle() {
        val c = controller()
        c.dispatch(RideEvent.UiStart(true, true))
        c.dispatch(RideEvent.Started(true))
        c.dispatch(RideEvent.StopRequested(StopReason.NOTIFICATION))
        assertEquals(RideState.Stopping(StopReason.NOTIFICATION, null), c.state.value)
        c.dispatch(RideEvent.ShutdownComplete)
        assertEquals(RideState.Off, c.state.value)
        assertEquals(
            listOf(DiagCode.STATE_STARTING, DiagCode.STATE_LISTENING, DiagCode.STATE_STOPPING, DiagCode.STATE_OFF),
            diag.snapshot().map { it.code },
        )
    }

    @Test fun start_service_failure_becomes_fault_and_releases() {
        val seen = mutableListOf<RideEffect>()
        val c = controller { e ->
            seen += e
            if (e == RideEffect.StartService) throw IllegalStateException("not allowed")
            // RunShutdown succeeds and the "service" reports completion
        }
        c.dispatch(RideEvent.UiStart(true, true))
        // StartService threw -> ErrorRaised -> Stopping + RunShutdown (handler returns) -> awaiting ShutdownComplete
        assertEquals(RideState.Stopping(StopReason.FAULT, FaultReason.SERVICE_ERROR), c.state.value)
        assertTrue(seen.contains(RideEffect.RunShutdown(StopReason.FAULT)))
        c.dispatch(RideEvent.ShutdownComplete)
        assertEquals(RideState.Fault(FaultReason.SERVICE_ERROR), c.state.value)
        assertTrue(diag.snapshot().any { it.code == DiagCode.EFFECT_START_SERVICE && it.outcome == Outcome.ERROR })
    }

    @Test fun shutdown_handler_failure_never_leaves_controller_stuck_in_stopping() {
        val c = controller { e -> if (e is RideEffect.RunShutdown) throw RuntimeException("release failed") }
        c.dispatch(RideEvent.UiStart(true, true))
        c.dispatch(RideEvent.Started(true))
        c.dispatch(RideEvent.StopRequested(StopReason.USER_UI))
        assertEquals(RideState.Off, c.state.value)
        assertTrue(diag.snapshot().any { it.code == DiagCode.EFFECT_SHUTDOWN && it.outcome == Outcome.ERROR })
    }

    @Test fun fault_state_is_logged_as_error_outcome() {
        val c = controller()
        c.dispatch(RideEvent.UiStart(true, true))
        c.dispatch(RideEvent.Started(true))
        c.dispatch(RideEvent.ErrorRaised(FaultReason.STT_INIT_FAILED))
        c.dispatch(RideEvent.ShutdownComplete)
        val last = diag.snapshot().last()
        assertEquals(DiagCode.FAULT_STT_INIT_FAILED, last.code)
        assertEquals(Outcome.ERROR, last.outcome)
    }

    @Test fun concurrent_dispatch_keeps_exactly_one_shutdown() {
        val shutdowns = java.util.concurrent.atomic.AtomicInteger()
        val c = controller { e -> if (e is RideEffect.RunShutdown) shutdowns.incrementAndGet() }
        c.dispatch(RideEvent.UiStart(true, true))
        c.dispatch(RideEvent.Started(true))
        val threads = List(8) { i ->
            Thread { c.dispatch(RideEvent.StopRequested(StopReason.entries[i % 3])) }
        }
        threads.forEach { it.start() }; threads.forEach { it.join() }
        assertEquals(1, shutdowns.get())
        assertTrue(c.state.value is RideState.Stopping)
    }
}

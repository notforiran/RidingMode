package com.ridemode.app.state

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RideReducerTest {
    private fun r(s: RideState, e: RideEvent) = RideReducer.reduce(s, e)

    private val states: List<RideState> = buildList {
        add(RideState.Off); add(RideState.Starting); add(RideState.Listening); add(RideState.WaitingForEarbuds)
        WindowKind.entries.forEach { add(RideState.ResponseWindow(it)) }
        add(RideState.InCall(true)); add(RideState.InCall(false))
        StopReason.entries.forEach { add(RideState.Stopping(it, null)) }
        FaultReason.entries.forEach { add(RideState.Stopping(StopReason.FAULT, it)); add(RideState.Fault(it)) }
    }

    private val events: List<RideEvent> = buildList {
        listOf(true, false).forEach { p -> listOf(true, false).forEach { v -> add(RideEvent.UiStart(p, v)) } }
        add(RideEvent.Started(true)); add(RideEvent.Started(false))
        StopReason.entries.forEach { add(RideEvent.StopRequested(it)) }
        add(RideEvent.ShutdownComplete)
        WindowKind.entries.forEach { add(RideEvent.WindowRequested(it)) }
        add(RideEvent.WindowClosed); add(RideEvent.CallActive); add(RideEvent.CallEnded)
        add(RideEvent.EarbudsDisconnected); add(RideEvent.EarbudsConnected)
        FaultReason.entries.forEach { add(RideEvent.ErrorRaised(it)) }
    }

    // ---------- exhaustive invariants over every (state, event) pair ----------

    @Test fun invariants_hold_for_every_state_and_event() {
        for (s in states) for (e in events) {
            val t = r(s, e)
            val ctx = "$s + $e -> ${t.state} ${t.effects}"

            // Shutdown effect appears iff a running state moves to Stopping, and then it is the only effect.
            val hasShutdown = t.effects.any { it is RideEffect.RunShutdown }
            if (hasShutdown) assertTrue(ctx, s.isRunning && t.state is RideState.Stopping)
            if (t.state is RideState.Stopping && s !is RideState.Stopping)
                assertEquals(ctx, 1, t.effects.size).also { assertTrue(ctx, hasShutdown) }

            // A running state never jumps straight to Off/Fault: it must pass through Stopping.
            if (s.isRunning) assertTrue(ctx, t.state !is RideState.Off && t.state !is RideState.Fault)

            // Stopping is left only by ShutdownComplete.
            if (s is RideState.Stopping && t.state != s) assertEquals(ctx, RideEvent.ShutdownComplete, e)

            // Service start only from Off/Fault with a visible activity and permissions.
            if (t.effects.contains(RideEffect.StartService)) {
                assertTrue(ctx, s is RideState.Off || s is RideState.Fault)
                assertTrue(ctx, e is RideEvent.UiStart && e.permissionsOk && e.activityVisible)
                assertEquals(ctx, RideState.Starting, t.state)
            }

            // Back to Listening from WaitingForEarbuds only when earbuds return.
            if (s is RideState.WaitingForEarbuds && t.state is RideState.Listening)
                assertEquals(ctx, RideEvent.EarbudsConnected, e)

            // Not running and not stopping states never gain a window or call state.
            if (s is RideState.Off || s is RideState.Fault)
                assertTrue(ctx, t.state is RideState.Off || t.state is RideState.Fault || t.state is RideState.Starting)
        }
    }

    // ---------- specific scenarios ----------

    @Test fun start_with_permissions_and_visible_activity() {
        val t = r(RideState.Off, RideEvent.UiStart(permissionsOk = true, activityVisible = true))
        assertEquals(RideState.Starting, t.state)
        assertEquals(listOf<RideEffect>(RideEffect.StartService), t.effects)
    }

    @Test fun start_without_permissions_explains_and_does_not_start() {
        val t = r(RideState.Off, RideEvent.UiStart(permissionsOk = false, activityVisible = true))
        assertEquals(RideState.Off, t.state)
        assertEquals(listOf<RideEffect>(RideEffect.ShowPermissionHelp), t.effects)
    }

    @Test fun start_from_background_is_refused() {
        val t = r(RideState.Off, RideEvent.UiStart(permissionsOk = true, activityVisible = false))
        assertEquals(RideState.Off, t.state)
        assertTrue(t.effects.isEmpty())
    }

    @Test fun start_after_fault_is_allowed() {
        val t = r(RideState.Fault(FaultReason.STT_INIT_FAILED), RideEvent.UiStart(true, true))
        assertEquals(RideState.Starting, t.state)
    }

    @Test fun started_picks_listening_or_waiting_by_real_earbud_presence() {
        assertEquals(RideState.Listening, r(RideState.Starting, RideEvent.Started(true)).state)
        assertEquals(RideState.WaitingForEarbuds, r(RideState.Starting, RideEvent.Started(false)).state)
    }

    @Test fun all_three_stop_sources_use_the_same_single_path() {
        for (reason in listOf(StopReason.USER_UI, StopReason.NOTIFICATION, StopReason.VOICE)) {
            val t = r(RideState.Listening, RideEvent.StopRequested(reason))
            assertEquals(RideState.Stopping(reason, null), t.state)
            assertEquals(listOf<RideEffect>(RideEffect.RunShutdown(reason)), t.effects)
            assertEquals(RideState.Off, r(t.state, RideEvent.ShutdownComplete).state)
        }
    }

    @Test fun double_stop_is_idempotent() {
        val stopping = RideState.Stopping(StopReason.USER_UI, null)
        val t = r(stopping, RideEvent.StopRequested(StopReason.VOICE))
        assertEquals(stopping, t.state)
        assertTrue(t.effects.isEmpty())
    }

    @Test fun error_stops_everything_then_shows_fault_with_reason() {
        val t = r(RideState.Listening, RideEvent.ErrorRaised(FaultReason.MIC_UNAVAILABLE))
        assertEquals(RideState.Stopping(StopReason.FAULT, FaultReason.MIC_UNAVAILABLE), t.state)
        assertEquals(RideState.Fault(FaultReason.MIC_UNAVAILABLE), r(t.state, RideEvent.ShutdownComplete).state)
    }

    @Test fun error_while_off_is_ignored() {
        assertEquals(RideState.Off, r(RideState.Off, RideEvent.ErrorRaised(FaultReason.SERVICE_ERROR)).state)
    }

    @Test fun incoming_call_preempts_other_windows_but_not_vice_versa() {
        val amb = RideState.ResponseWindow(WindowKind.AMBIGUITY)
        assertEquals(RideState.ResponseWindow(WindowKind.INCOMING_CALL),
            r(amb, RideEvent.WindowRequested(WindowKind.INCOMING_CALL)).state)
        val inc = RideState.ResponseWindow(WindowKind.INCOMING_CALL)
        assertEquals(inc, r(inc, RideEvent.WindowRequested(WindowKind.SIM_CHOICE)).state)
        assertEquals(amb, r(amb, RideEvent.WindowRequested(WindowKind.SIM_CHOICE)).state)
    }

    @Test fun window_close_returns_to_listening() {
        assertEquals(RideState.Listening, r(RideState.ResponseWindow(WindowKind.CONFIRM), RideEvent.WindowClosed).state)
        assertEquals(RideState.Listening, r(RideState.Listening, RideEvent.WindowClosed).state)
    }

    @Test fun earbuds_drop_cancels_window_and_waits() {
        assertEquals(RideState.WaitingForEarbuds,
            r(RideState.ResponseWindow(WindowKind.SIM_CHOICE), RideEvent.EarbudsDisconnected).state)
        assertEquals(RideState.WaitingForEarbuds, r(RideState.Listening, RideEvent.EarbudsDisconnected).state)
        assertEquals(RideState.Listening, r(RideState.WaitingForEarbuds, RideEvent.EarbudsConnected).state)
    }

    @Test fun call_end_restores_state_matching_current_earbud_presence() {
        val inCall = r(RideState.Listening, RideEvent.CallActive).state
        assertEquals(RideState.InCall(true), inCall)
        assertEquals(RideState.Listening, r(inCall, RideEvent.CallEnded).state)

        val dropped = r(inCall, RideEvent.EarbudsDisconnected).state
        assertEquals(RideState.InCall(false), dropped)
        assertEquals(RideState.WaitingForEarbuds, r(dropped, RideEvent.CallEnded).state)

        val back = r(dropped, RideEvent.EarbudsConnected).state
        assertEquals(RideState.Listening, r(back, RideEvent.CallEnded).state)
    }

    @Test fun call_during_waiting_for_earbuds_returns_to_waiting() {
        val inCall = r(RideState.WaitingForEarbuds, RideEvent.CallActive).state
        assertEquals(RideState.InCall(false), inCall)
        assertEquals(RideState.WaitingForEarbuds, r(inCall, RideEvent.CallEnded).state)
    }
}

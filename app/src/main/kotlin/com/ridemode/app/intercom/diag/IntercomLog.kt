package com.ridemode.app.intercom.diag

import com.ridemode.app.diagnostics.DiagCode
import com.ridemode.app.diagnostics.DiagEvent
import com.ridemode.app.diagnostics.DiagSink
import com.ridemode.app.diagnostics.Outcome
import com.ridemode.app.diagnostics.Subsystem

/**
 * Enumerated-only Diagnostics bridge for the Rider Intercom module.
 * Secrets (passwords, keys, tokens) are never accepted or logged.
 */
class IntercomLog(
    private val sink: DiagSink,
    private val now: () -> Long = System::currentTimeMillis,
) {
    fun event(code: DiagCode, outcome: Outcome = Outcome.OK, latencyMs: Long? = null) {
        sink.record(
            DiagEvent(
                timeMs = now(),
                subsystem = Subsystem.INTERCOM,
                code = code,
                outcome = outcome,
                latencyMs = latencyMs,
            ),
        )
    }
}

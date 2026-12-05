package com.ridemode.app.core

import com.ridemode.app.diagnostics.DiagCode
import com.ridemode.app.diagnostics.DiagEvent
import com.ridemode.app.diagnostics.DiagSink
import com.ridemode.app.diagnostics.Outcome
import com.ridemode.app.diagnostics.Subsystem
import kotlin.coroutines.cancellation.CancellationException

/**
 * Error boundary for a subsystem call. The failure is recorded (enumerated code only, never the
 * exception message, which may contain user content) and returned to the caller, who must handle
 * it; it is not swallowed. Coroutine cancellation is always rethrown.
 */
inline fun <T> guarded(
    sink: DiagSink,
    subsystem: Subsystem,
    code: DiagCode,
    now: () -> Long = System::currentTimeMillis,
    block: () -> T,
): Result<T> =
    try {
        Result.success(block())
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        sink.record(DiagEvent(now(), subsystem, code, Outcome.ERROR))
        Result.failure(e)
    }

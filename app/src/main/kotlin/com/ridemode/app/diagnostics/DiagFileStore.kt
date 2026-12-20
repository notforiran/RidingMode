package com.ridemode.app.diagnostics

import java.io.File

/**
 * Small rotating diagnostics file (max [maxEvents] lines) persisted on state changes and faults
 * so post-mortem inspection survives process kills (ADR-008).
 */
class DiagFileStore(
    private val file: File,
    private val maxEvents: Int = 300,
) : DiagSink {
    private val lock = Any()
    private val lines = ArrayDeque<String>(maxEvents)

    init {
        loadExisting().forEach { lines.addLast(DiagLine.encode(it)) }
    }

    fun loadExisting(): List<DiagEvent> = synchronized(lock) {
        if (!file.exists()) return emptyList()
        return try {
            file.readLines()
                .mapNotNull { DiagLine.decode(it.trim()) }
                .takeLast(maxEvents)
        } catch (_: Exception) {
            emptyList()
        }
    }

    override fun record(event: DiagEvent) {
        // Keep persisted log compact: skip high-frequency routine RTT/BW spam so full rides fit.
        val isRoutineIntercomTelemetry = event.subsystem == Subsystem.INTERCOM && (
            (event.code == DiagCode.INTERCOM_PING_RTT && (event.latencyMs ?: 0L) < HIGH_RTT_PERSIST_MS) ||
                event.code == DiagCode.INTERCOM_BW_CHANGED
            )
        if (isRoutineIntercomTelemetry) return

        val isIntercomSignificant = event.subsystem == Subsystem.INTERCOM &&
            event.code != DiagCode.INTERCOM_PING_RTT &&
            event.code != DiagCode.INTERCOM_BW_CHANGED
        val shouldFlush = event.subsystem == Subsystem.STATE ||
            event.outcome == Outcome.ERROR ||
            event.code == DiagCode.STOPPED_BY_SYSTEM ||
            isIntercomSignificant
        synchronized(lock) {
            if (lines.size >= maxEvents) lines.removeFirst()
            lines.addLast(DiagLine.encode(event))
            if (shouldFlush) flushLocked()
        }
    }

    companion object {
        const val HIGH_RTT_PERSIST_MS = 250L
    }

    fun flush() {
        synchronized(lock) { flushLocked() }
    }

    private fun flushLocked() {
        try {
            file.parentFile?.mkdirs()
            val tmp = File(file.parentFile, "${file.name}.tmp")
            tmp.writeText(lines.joinToString("\n"))
            if (!tmp.renameTo(file)) {
                file.writeText(lines.joinToString("\n"))
                tmp.delete()
            }
        } catch (_: Exception) {
            // Diagnostics must never crash the app.
        }
    }
}

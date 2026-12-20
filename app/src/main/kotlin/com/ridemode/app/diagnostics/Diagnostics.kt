package com.ridemode.app.diagnostics

/**
 * Diagnostics events carry ONLY enumerated values and numbers. There is deliberately no
 * free-text field, so contact names, numbers, notification text and audio cannot be logged.
 */
enum class Subsystem { APP, STATE, SERVICE, SPEECH, TTS, AUDIO, PHONE, MEDIA, NOTIFICATIONS, UI, PERMISSIONS, INTERCOM }

enum class Outcome { OK, REJECTED, ERROR }

enum class DiagCode {
    APP_CREATED,
    STATE_OFF, STATE_STARTING, STATE_LISTENING, STATE_RESPONSE_WINDOW, STATE_IN_CALL,
    STATE_WAITING_EARBUDS, STATE_STOPPING, STATE_FAULT,
    STOPPED_BY_SYSTEM,
    EFFECT_START_SERVICE, EFFECT_SHUTDOWN, EFFECT_PERMISSION_HELP,
    FAULT_STT_INIT_FAILED, FAULT_MIC_UNAVAILABLE, FAULT_PERMISSION_REVOKED,
    FAULT_TTS_UNAVAILABLE, FAULT_SERVICE_ERROR,

    // Audio & Bluetooth
    AUDIO_FOCUS_GAINED, AUDIO_FOCUS_LOST, BT_CONNECTED, BT_DISCONNECTED,
    INPUT_PHONE_MIC, INPUT_EARBUD_MIC, EARCON_PLAYED,

    // TTS
    TTS_INIT_OK, TTS_INIT_FAILED, TTS_SPOKEN, TTS_DROPPED, TTS_INTERRUPTED,

    // Speech & Wake Gate
    SPEECH_MODEL_LOAD_OK, SPEECH_MODEL_LOAD_FAILED,
    SPEECH_WAKE_DETECTED, SPEECH_COMMAND_ACCEPTED, SPEECH_COMMAND_REJECTED,
    SPEECH_REJECTED_UNK, SPEECH_REJECTED_NO_WAKE, SPEECH_REJECTED_NOT_CATALOG,
    SPEECH_DUPLICATE_IGNORED, SPEECH_LOW_CONFIDENCE, SPEECH_SESSION_RETRY, SPEECH_MIC_ERROR,

    // Phone & Calls
    CALL_PLACED, CALL_AMBIGUOUS, CALL_CONFIRM_ASKED, CALL_NO_MATCH,
    CALL_ACCEPTED, CALL_REJECTED, CALL_ENDED, CALL_END_FAILED,
    CALL_INCOMING, CALL_SIM_ASKED,
    CALL_VOICE_CAP_SUPPORTED, CALL_VOICE_CAP_UNSUPPORTED,

    // Media
    MEDIA_PLAY_RESUMED, MEDIA_KEY_DISPATCHED, MEDIA_PLAYER_LAUNCHED,
    MEDIA_NO_SESSION, MEDIA_PAUSED, MEDIA_NEXT, MEDIA_PREVIOUS, MEDIA_VOLUME_CHANGED,

    // Notifications
    NOTIF_SPOKEN, NOTIF_QUEUED, NOTIF_DROPPED, NOTIF_FILTERED,
    NOTIF_LISTENER_CONNECTED, NOTIF_LISTENER_DISCONNECTED,

    // Permissions & UI
    PERM_CHECK_OK, PERM_MISSING, BATTERY_EXEMPTION_REQUESTED,
    UI_ONBOARDING_COMPLETED, UI_REPORT_COPIED,

    // Rider Intercom
    INTERCOM_VISIBLE_START, INTERCOM_VISIBLE_STOP,
    INTERCOM_FIND_START, INTERCOM_FIND_STOP,
    INTERCOM_PAIR_OK, INTERCOM_PAIR_REJECTED, INTERCOM_PAIR_LOCKOUT, INTERCOM_FORGET,
    INTERCOM_SESSION_START, INTERCOM_SESSION_STOP,
    INTERCOM_LINK_UP, INTERCOM_LINK_DOWN, INTERCOM_BW_CHANGED,
    INTERCOM_MUTE_ON, INTERCOM_MUTE_OFF,
    INTERCOM_TONE_CONNECT, INTERCOM_TONE_DISCONNECT,
    INTERCOM_ROUTE_READY, INTERCOM_ROUTE_ERROR,
    INTERCOM_CALL_PAUSED, INTERCOM_CALL_RESUMED,
    INTERCOM_JITTER_DROP, INTERCOM_JITTER_UNDERRUN,
    INTERCOM_PING_RTT, INTERCOM_RECONNECT_ATTEMPT, INTERCOM_ERROR,
    // Reconnect & Transport Diagnostics (numeric field holds status/reason code, zero PII)
    INTERCOM_RECONNECT_ROLE, INTERCOM_ADV_START, INTERCOM_ADV_FAIL,
    INTERCOM_DISC_START, INTERCOM_DISC_FAIL,
    INTERCOM_PEER_FOUND, INTERCOM_PEER_REJECTED,
    INTERCOM_CONN_REQ_FAIL, INTERCOM_CONN_INIT, INTERCOM_CONN_RESULT,
    INTERCOM_AUTH_TIMEOUT, INTERCOM_HANDSHAKE_OK, INTERCOM_DROP_REASON,
    // Group Intercom
    INTERCOM_GROUP_START, INTERCOM_GROUP_STOP,
    INTERCOM_GROUP_PEER_JOIN, INTERCOM_GROUP_PEER_LEFT,
    INTERCOM_GROUP_ERROR,
}

data class DiagEvent(
    val timeMs: Long,
    val subsystem: Subsystem,
    val code: DiagCode,
    val outcome: Outcome = Outcome.OK,
    val latencyMs: Long? = null,
)

fun interface DiagSink {
    fun record(event: DiagEvent)
}

/** Fixed-capacity, thread-safe in-memory ring of the most recent events. */
class DiagBuffer(private val capacity: Int = 500) : DiagSink {
    init { require(capacity > 0) }

    private val events = ArrayDeque<DiagEvent>(capacity)

    override fun record(event: DiagEvent) {
        synchronized(events) {
            if (events.size == capacity) events.removeFirst()
            events.addLast(event)
        }
    }

    fun snapshot(): List<DiagEvent> = synchronized(events) { events.toList() }

    fun seed(initial: List<DiagEvent>) {
        synchronized(events) {
            events.clear()
            for (e in initial.takeLast(capacity)) {
                events.addLast(e)
            }
        }
    }

    /** Text for the "Copy report" button. Enumerated fields only. */
    fun report(): String = snapshot().joinToString("\n") { DiagLine.encode(it) }
}

/** One event per line: `timeMs|SUBSYSTEM|CODE|OUTCOME|latencyMs-or-empty`. Used for report and crash file. */
object DiagLine {
    fun encode(e: DiagEvent): String =
        "${e.timeMs}|${e.subsystem.name}|${e.code.name}|${e.outcome.name}|${e.latencyMs ?: ""}"

    /** Returns null for any malformed line (e.g. a torn write after a kill). */
    fun decode(line: String): DiagEvent? {
        val p = line.split('|')
        if (p.size != 5) return null
        return try {
            DiagEvent(
                timeMs = p[0].toLong(),
                subsystem = Subsystem.valueOf(p[1]),
                code = DiagCode.valueOf(p[2]),
                outcome = Outcome.valueOf(p[3]),
                latencyMs = p[4].takeIf { it.isNotEmpty() }?.toLong(),
            )
        } catch (_: IllegalArgumentException) {
            null
        }
    }
}

/** Fan-out to several sinks; one failing sink never blocks the others. */
class TeeSink(private vararg val sinks: DiagSink) : DiagSink {
    override fun record(event: DiagEvent) {
        for (s in sinks) {
            try { s.record(event) } catch (_: Exception) { /* diagnostics must never crash the app */ }
        }
    }
}

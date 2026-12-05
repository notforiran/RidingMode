package com.ridemode.app.core

import com.ridemode.app.state.WindowKind

sealed interface VoiceCommand {
    val id: String

    data object StopRide : VoiceCommand { override val id = "STOP_RIDE" }
    data object Cancel : VoiceCommand { override val id = "CANCEL" }
    data class Call(val query: String) : VoiceCommand { override val id = "CALL:${query.lowercase()}" }
    data object EndCall : VoiceCommand { override val id = "END_CALL" }
    data object Play : VoiceCommand { override val id = "PLAY" }
    data object Pause : VoiceCommand { override val id = "PAUSE" }
    data object Next : VoiceCommand { override val id = "NEXT" }
    data object Previous : VoiceCommand { override val id = "PREVIOUS" }
    data object VolumeUp : VoiceCommand { override val id = "VOL_UP" }
    data object VolumeDown : VoiceCommand { override val id = "VOL_DOWN" }
    data object Mute : VoiceCommand { override val id = "MUTE" }
    data object Unmute : VoiceCommand { override val id = "UNMUTE" }
}

sealed interface WindowCommand {
    data object Answer : WindowCommand
    data object Reject : WindowCommand
    data object First : WindowCommand
    data object Second : WindowCommand
    data object One : WindowCommand
    data object Two : WindowCommand
    data object Yes : WindowCommand
    data object No : WindowCommand
    data object Cancel : WindowCommand
}

/** Prevents the same command from firing twice within [windowMs] (e.g. double decode or echo). */
class DuplicateCommandGuard(
    private val windowMs: Long = 1_500L,
    private val now: () -> Long = System::currentTimeMillis,
) {
    private var lastId: String? = null
    private var lastAtMs: Long = 0L

    @Synchronized
    fun shouldAccept(commandId: String): Boolean {
        val t = now()
        if (lastId == commandId && (t - lastAtMs) < windowMs) return false
        lastId = commandId
        lastAtMs = t
        return true
    }

    @Synchronized
    fun reset() {
        lastId = null
        lastAtMs = 0L
    }
}

object GrammarBuilder {
    private val basePhrases = listOf(
        "ride",
        "ride stop",
        "ride off",
        "ride power off",
        "ride cancel",
        "ride play",
        "ride play music",
        "ride resume",
        "ride resume music",
        "ride start music",
        "ride pause",
        "ride pause music",
        "ride stop music",
        "ride next",
        "ride next track",
        "ride next song",
        "ride skip",
        "ride previous",
        "ride previous track",
        "ride back",
        "ride volume up",
        "ride volume down",
        "ride mute",
        "ride unmute",
    )

    private val postWakeBodyPhrases = listOf(
        "stop",
        "off",
        "power off",
        "cancel",
        "play",
        "play music",
        "resume",
        "resume music",
        "start music",
        "pause",
        "pause music",
        "stop music",
        "next",
        "next track",
        "next song",
        "skip",
        "previous",
        "previous track",
        "back",
        "volume up",
        "volume down",
        "mute",
        "unmute",
    )

    private val endCallPhrases = listOf(
        "ride end call",
        "ride hang up",
        "ride disconnect",
    )

    fun listeningPhrases(contactPhrases: List<String>, includeEndCall: Boolean): List<String> {
        val out = LinkedHashSet<String>(basePhrases.size + postWakeBodyPhrases.size + contactPhrases.size * 2 + 8)
        out.addAll(basePhrases)
        out.addAll(postWakeBodyPhrases)
        if (includeEndCall) {
            out.addAll(endCallPhrases)
            out.addAll(listOf("end call", "hang up", "disconnect"))
        }
        for (raw in contactPhrases) {
            val clean = normalizeTokens(raw)
            if (clean.isNotEmpty()) {
                out.add("ride call $clean")
                out.add("call $clean")
            }
        }
        out.add("[unk]")
        return out.toList()
    }

    fun windowPhrases(kind: WindowKind): List<String> = when (kind) {
        WindowKind.INCOMING_CALL -> listOf("answer", "accept", "pick up", "reject", "decline", "ignore", "[unk]")
        WindowKind.AMBIGUITY -> listOf("first", "second", "cancel", "[unk]")
        WindowKind.SIM_CHOICE -> listOf("one", "two", "sim one", "sim two", "cancel", "[unk]")
        WindowKind.CONFIRM -> listOf("yes", "no", "[unk]")
    }

    /** Encodes a phrase list as a JSON string array for Vosk grammar mode. */
    fun toVoskGrammarJson(phrases: List<String>): String =
        phrases.joinToString(prefix = "[", postfix = "]", separator = ",") { p ->
            "\"" + p.replace("\\", "\\\\").replace("\"", "\\\"") + "\""
        }

    internal fun normalizeTokens(input: String): String =
        input.lowercase()
            .replace(Regex("[^a-z0-9\\s]"), " ")
            .trim()
            .replace(Regex("\\s+"), " ")
}

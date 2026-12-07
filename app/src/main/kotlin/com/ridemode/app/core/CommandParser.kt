package com.ridemode.app.core

import com.ridemode.app.state.WindowKind

data class SpeechHypothesis(
    val text: String,
    val minWordConfidence: Float,
    val avgWordConfidence: Float,
)

sealed interface ParseResult {
    data class Matched(val command: VoiceCommand) : ParseResult
    data object WakeOnly : ParseResult
    data class Rejected(val reason: RejectReason) : ParseResult
}

enum class RejectReason {
    EMPTY_OR_UNK,
    LOW_CONFIDENCE,
    MISSING_WAKE_WORD,
    NOT_IN_CATALOG,
}

object CommandParser {
    const val DEFAULT_MIN_CONFIDENCE = 0.35f

    /**
     * Fast-path matcher for partial speech results so commands execute immediately without waiting
     * for trailing silence in noisy environments.
     */
    fun parseEarlyPartial(
        partialText: String,
        includeEndCall: Boolean,
        knownContactTokens: Set<String>,
        allowWithoutWake: Boolean = false,
    ): VoiceCommand? {
        val cleaned = partialText.replace("[unk]", " ").trim()
        val norm = GrammarBuilder.normalizeTokens(cleaned)
        if (norm.isEmpty() || norm == "ride") return null
        var body = norm
        if (body.startsWith("ride ")) {
            while (body.startsWith("ride ")) {
                body = body.removePrefix("ride ").trim()
            }
        } else if (!allowWithoutWake) {
            return null
        }
        if (body.isEmpty()) return null
        return when (body) {
            "off", "power off" -> VoiceCommand.StopRide
            "cancel" -> VoiceCommand.Cancel
            "end call", "hang up", "disconnect" -> if (includeEndCall) VoiceCommand.EndCall else null
            "play music", "resume", "resume music", "start music" -> VoiceCommand.Play
            "pause music", "stop music" -> VoiceCommand.Pause
            "next", "next track", "next song", "skip" -> VoiceCommand.Next
            "previous", "previous track", "back" -> VoiceCommand.Previous
            "volume up" -> VoiceCommand.VolumeUp
            "volume down" -> VoiceCommand.VolumeDown
            "mute" -> VoiceCommand.Mute
            "unmute" -> VoiceCommand.Unmute
            else -> if (body.startsWith("call ")) {
                val target = body.removePrefix("call ").trim()
                if (target.isNotEmpty() && knownContactTokens.contains(target)) {
                    VoiceCommand.Call(target)
                } else {
                    null
                }
            } else {
                null
            }
        }
    }

    fun parseListening(
        hypothesis: SpeechHypothesis,
        includeEndCall: Boolean,
        allowWithoutWake: Boolean = false,
        minConfidence: Float = DEFAULT_MIN_CONFIDENCE,
    ): ParseResult {
        val withoutTrailingUnk = hypothesis.text.replace(Regex("(\\[unk\\]\\s*)+$"), "").trim()
        val norm = GrammarBuilder.normalizeTokens(withoutTrailingUnk)
        if (norm.isEmpty() || withoutTrailingUnk.contains("[unk]")) {
            return ParseResult.Rejected(RejectReason.EMPTY_OR_UNK)
        }
        if (hypothesis.avgWordConfidence < minConfidence || hypothesis.minWordConfidence < minConfidence * 0.75f) {
            return ParseResult.Rejected(RejectReason.LOW_CONFIDENCE)
        }
        if (norm == "ride") return ParseResult.WakeOnly
        var body = norm
        if (body.startsWith("ride ")) {
            while (body.startsWith("ride ")) {
                body = body.removePrefix("ride ").trim()
            }
            if (body.isEmpty()) return ParseResult.WakeOnly
        } else if (!allowWithoutWake) {
            return ParseResult.Rejected(RejectReason.MISSING_WAKE_WORD)
        }
        val cmd: VoiceCommand? = when (body) {
            "stop", "off", "power off" -> VoiceCommand.StopRide
            "cancel" -> VoiceCommand.Cancel
            "end call", "hang up", "disconnect" -> if (includeEndCall) VoiceCommand.EndCall else null
            "play", "play music", "resume", "resume music", "start music" -> VoiceCommand.Play
            "pause", "pause music", "stop music" -> VoiceCommand.Pause
            "next", "next track", "next song", "skip" -> VoiceCommand.Next
            "previous", "previous track", "back" -> VoiceCommand.Previous
            "volume up" -> VoiceCommand.VolumeUp
            "volume down" -> VoiceCommand.VolumeDown
            "mute" -> VoiceCommand.Mute
            "unmute" -> VoiceCommand.Unmute
            else -> if (body.startsWith("call ")) {
                val target = body.removePrefix("call ").trim()
                if (target.isNotEmpty()) VoiceCommand.Call(target) else null
            } else {
                null
            }
        }
        return cmd?.let { ParseResult.Matched(it) } ?: ParseResult.Rejected(RejectReason.NOT_IN_CATALOG)
    }

    fun parseWindowEarlyPartial(
        partialText: String,
        kind: WindowKind,
    ): WindowCommand? {
        val cleaned = partialText.replace("[unk]", " ").trim()
        val norm = GrammarBuilder.normalizeTokens(cleaned)
        if (norm.isEmpty()) return null
        return matchWindowNorm(norm, kind)
    }

    fun parseWindow(
        hypothesis: SpeechHypothesis,
        kind: WindowKind,
        minConfidence: Float = 0.30f,
    ): WindowCommand? {
        val withoutTrailingUnk = hypothesis.text.replace(Regex("(\\[unk\\]\\s*)+$"), "").trim()
        val norm = GrammarBuilder.normalizeTokens(withoutTrailingUnk)
        if (norm.isEmpty() || withoutTrailingUnk.contains("[unk]")) return null
        if (hypothesis.avgWordConfidence < minConfidence) return null
        return matchWindowNorm(norm, kind)
    }

    private fun matchWindowNorm(norm: String, kind: WindowKind): WindowCommand? = when (kind) {
        WindowKind.INCOMING_CALL -> when (norm) {
            "answer", "accept", "pick up" -> WindowCommand.Answer
            "reject", "decline", "ignore" -> WindowCommand.Reject
            else -> null
        }
        WindowKind.AMBIGUITY -> when (norm) {
            "first" -> WindowCommand.First
            "second" -> WindowCommand.Second
            "cancel" -> WindowCommand.Cancel
            else -> null
        }
        WindowKind.SIM_CHOICE -> when (norm) {
            "one", "sim one" -> WindowCommand.One
            "two", "sim two" -> WindowCommand.Two
            "cancel" -> WindowCommand.Cancel
            else -> null
        }
        WindowKind.CONFIRM -> when (norm) {
            "yes" -> WindowCommand.Yes
            "no" -> WindowCommand.No
            else -> null
        }
    }
}

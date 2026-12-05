package com.ridemode.app.tts

import kotlinx.coroutines.flow.StateFlow

enum class SpeechPriority(val rank: Int) {
    NOTIFICATION(0),
    COMMAND_REPLY(1),
    INCOMING_CALL(2),
}

enum class TtsHealth { UNINITIALIZED, READY, UNAVAILABLE }

interface Speaker {
    val health: StateFlow<TtsHealth>
    val isSpeaking: StateFlow<Boolean>

    fun initialize()
    fun speak(text: String, priority: SpeechPriority, onDone: (() -> Unit)? = null)
    fun stopAll()
    fun setMutedForCall(muted: Boolean)
    fun setEarbudsConnected(connected: Boolean)
    fun release()
}

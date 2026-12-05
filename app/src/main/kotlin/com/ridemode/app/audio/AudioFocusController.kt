package com.ridemode.app.audio

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import com.ridemode.app.diagnostics.DiagCode
import com.ridemode.app.diagnostics.DiagEvent
import com.ridemode.app.diagnostics.DiagSink
import com.ridemode.app.diagnostics.Outcome
import com.ridemode.app.diagnostics.Subsystem

class AudioFocusController(
    context: Context,
    private val diag: DiagSink,
    private val now: () -> Long = System::currentTimeMillis,
) {
    private val audioManager = context.getSystemService(AudioManager::class.java)
    private var currentRequest: AudioFocusRequest? = null

    private val speechAttributes = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
        .build()

    fun requestDuckingFocus(onFocusLost: () -> Unit): Boolean {
        abandonFocus()
        val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
            .setAudioAttributes(speechAttributes)
            .setAcceptsDelayedFocusGain(false)
            .setOnAudioFocusChangeListener { change ->
                if (change == AudioManager.AUDIOFOCUS_LOSS ||
                    change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT
                ) {
                    diag.record(DiagEvent(now(), Subsystem.AUDIO, DiagCode.AUDIO_FOCUS_LOST, Outcome.OK))
                    onFocusLost()
                }
            }
            .build()
        val result = audioManager.requestAudioFocus(req)
        return if (result == AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
            currentRequest = req
            diag.record(DiagEvent(now(), Subsystem.AUDIO, DiagCode.AUDIO_FOCUS_GAINED))
            true
        } else {
            diag.record(DiagEvent(now(), Subsystem.AUDIO, DiagCode.AUDIO_FOCUS_LOST, Outcome.REJECTED))
            false
        }
    }

    fun abandonFocus() {
        currentRequest?.let { req ->
            try {
                audioManager.abandonAudioFocusRequest(req)
            } catch (_: Exception) {
            }
            currentRequest = null
        }
    }
}

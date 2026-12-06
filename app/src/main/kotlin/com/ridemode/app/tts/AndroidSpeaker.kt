package com.ridemode.app.tts

import android.content.Context
import android.media.AudioAttributes
import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import com.ridemode.app.audio.AudioFocusController
import com.ridemode.app.diagnostics.DiagCode
import com.ridemode.app.diagnostics.DiagEvent
import com.ridemode.app.diagnostics.DiagSink
import com.ridemode.app.diagnostics.Outcome
import com.ridemode.app.diagnostics.Subsystem
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.util.Locale
import java.util.UUID

/**
 * Priority-queued Android TextToSpeech wrapper with ducking AudioFocus and call/earbud safety.
 * Never speaks over the phone speaker when earbuds are disconnected, and stays silent during calls.
 */
class AndroidSpeaker(
    private val context: Context,
    private val focus: AudioFocusController,
    private val diag: DiagSink,
    private val scope: CoroutineScope? = null,
    private val onCooldownNeeded: (Long) -> Unit = {},
    private val now: () -> Long = System::currentTimeMillis,
) : Speaker {

    private data class QueuedUtterance(
        val id: String,
        val text: String,
        val priority: SpeechPriority,
        val onDone: (() -> Unit)?,
    )

    private val lock = Any()
    private val queue = ArrayDeque<QueuedUtterance>()
    private var tts: TextToSpeech? = null
    private var current: QueuedUtterance? = null
    private var watchdogJob: Job? = null
    private var mutedForCall = false
    private var earbudsConnected = false

    private val _health = MutableStateFlow(TtsHealth.UNINITIALIZED)
    override val health: StateFlow<TtsHealth> = _health.asStateFlow()

    private val _isSpeaking = MutableStateFlow(false)
    override val isSpeaking: StateFlow<Boolean> = _isSpeaking.asStateFlow()

    override fun initialize() {
        synchronized(lock) {
            if (tts != null) return
        }
        try {
            val engine = TextToSpeech(context.applicationContext) { status ->
                onInitResult(status)
            }
            synchronized(lock) { tts = engine }
        } catch (_: Exception) {
            _health.value = TtsHealth.UNAVAILABLE
            diag.record(DiagEvent(now(), Subsystem.TTS, DiagCode.TTS_INIT_FAILED, Outcome.ERROR))
        }
    }

    private fun onInitResult(status: Int) {
        val engine = synchronized(lock) { tts } ?: return
        if (status != TextToSpeech.SUCCESS) {
            _health.value = TtsHealth.UNAVAILABLE
            diag.record(DiagEvent(now(), Subsystem.TTS, DiagCode.TTS_INIT_FAILED, Outcome.ERROR))
            stopAll()
            return
        }
        var langRes = engine.setLanguage(Locale.UK)
        if (langRes == TextToSpeech.LANG_MISSING_DATA || langRes == TextToSpeech.LANG_NOT_SUPPORTED) {
            langRes = engine.setLanguage(Locale.US)
        }
        if (langRes == TextToSpeech.LANG_MISSING_DATA || langRes == TextToSpeech.LANG_NOT_SUPPORTED) {
            _health.value = TtsHealth.UNAVAILABLE
            diag.record(DiagEvent(now(), Subsystem.TTS, DiagCode.TTS_INIT_FAILED, Outcome.ERROR))
            stopAll()
            return
        }
        // Pick the highest-quality offline British English voice available on the device.
        try {
            val ukOffline = engine.voices
                ?.filter { v ->
                    v.locale.language.equals("en", ignoreCase = true) &&
                        v.locale.country.equals("GB", ignoreCase = true) &&
                        !v.isNetworkConnectionRequired
                }
                ?.sortedWith(
                    compareByDescending<android.speech.tts.Voice> { it.quality }
                        .thenByDescending { it.name.contains("gba", ignoreCase = true) || it.name.contains("gbd", ignoreCase = true) }
                        .thenBy { it.latency },
                )
            val best = ukOffline?.firstOrNull()
            if (best != null) {
                engine.voice = best
            }
            engine.setSpeechRate(0.96f)
            engine.setPitch(0.98f)
        } catch (_: Exception) {
        }
        engine.setAudioAttributes(
            AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build(),
        )
        engine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) {
                _isSpeaking.value = true
            }

            override fun onDone(utteranceId: String?) {
                handleUtteranceFinished(utteranceId, Outcome.OK)
            }

            @Deprecated("Deprecated in Java")
            override fun onError(utteranceId: String?) {
                handleUtteranceFinished(utteranceId, Outcome.ERROR)
            }

            override fun onError(utteranceId: String?, errorCode: Int) {
                handleUtteranceFinished(utteranceId, Outcome.ERROR)
            }
        })
        _health.value = TtsHealth.READY
        diag.record(DiagEvent(now(), Subsystem.TTS, DiagCode.TTS_INIT_OK))
        pumpNext()
    }

    override fun speak(text: String, priority: SpeechPriority, onDone: (() -> Unit)?) {
        val clean = text.trim()
        if (clean.isEmpty()) {
            onDone?.invoke()
            return
        }
        val shouldDrop = synchronized(lock) {
            mutedForCall || !earbudsConnected || _health.value == TtsHealth.UNAVAILABLE
        }
        if (shouldDrop) {
            diag.record(DiagEvent(now(), Subsystem.TTS, DiagCode.TTS_DROPPED, Outcome.REJECTED))
            onDone?.invoke()
            return
        }
        val item = QueuedUtterance(UUID.randomUUID().toString(), clean, priority, onDone)
        var preemptCurrent = false
        synchronized(lock) {
            val active = current
            if (active != null && priority.rank > active.priority.rank) {
                preemptCurrent = true
                queue.addFirst(item)
            } else {
                // Insert in descending priority order while preserving FIFO within same priority.
                val idx = queue.indexOfFirst { it.priority.rank < priority.rank }
                if (idx < 0) queue.addLast(item) else queue.add(idx, item)
            }
        }
        if (preemptCurrent) {
            diag.record(DiagEvent(now(), Subsystem.TTS, DiagCode.TTS_INTERRUPTED))
            try { tts?.stop() } catch (_: Exception) { }
            synchronized(lock) { current = null }
            _isSpeaking.value = false
        }
        pumpNext()
    }

    override fun stopAll() {
        val callbacks = mutableListOf<(() -> Unit)?>()
        synchronized(lock) {
            current?.let { callbacks.add(it.onDone) }
            current = null
            while (queue.isNotEmpty()) callbacks.add(queue.removeFirst().onDone)
        }
        try { tts?.stop() } catch (_: Exception) { }
        _isSpeaking.value = false
        focus.abandonFocus()
        callbacks.forEach { it?.invoke() }
    }

    override fun setMutedForCall(muted: Boolean) {
        synchronized(lock) { mutedForCall = muted }
        if (muted) stopAll()
    }

    override fun setEarbudsConnected(connected: Boolean) {
        synchronized(lock) { earbudsConnected = connected }
        if (!connected) stopAll()
    }

    override fun release() {
        stopAll()
        val engine = synchronized(lock) {
            val e = tts
            tts = null
            e
        }
        try { engine?.shutdown() } catch (_: Exception) { }
        _health.value = TtsHealth.UNINITIALIZED
    }

    private fun pumpNext() {
        val next: QueuedUtterance
        val engine: TextToSpeech
        synchronized(lock) {
            if (current != null) return
            if (mutedForCall || !earbudsConnected) {
                queue.clear()
                return
            }
            if (_health.value != TtsHealth.READY) return
            next = queue.removeFirstOrNull() ?: return
            engine = tts ?: return
            current = next
        }

        focus.requestDuckingFocus {
            if (next.priority != SpeechPriority.INCOMING_CALL) {
                stopAll()
            }
        }
        _isSpeaking.value = true
        watchdogJob?.cancel()
        watchdogJob = scope?.launch {
            val maxWaitMs = maxOf(5_000L, next.text.length * 120L + 3_000L)
            delay(maxWaitMs)
            handleUtteranceFinished(next.id, Outcome.ERROR)
        }
        val params = Bundle()
        val res = try {
            engine.speak(next.text, TextToSpeech.QUEUE_FLUSH, params, next.id)
        } catch (_: Exception) {
            TextToSpeech.ERROR
        }
        if (res != TextToSpeech.SUCCESS) {
            handleUtteranceFinished(next.id, Outcome.ERROR)
        }
    }

    private fun handleUtteranceFinished(utteranceId: String?, outcome: Outcome) {
        val finished: QueuedUtterance?
        val moreQueued: Boolean
        synchronized(lock) {
            val active = current
            if (active != null && (utteranceId == null || active.id == utteranceId)) {
                finished = active
                current = null
                watchdogJob?.cancel()
                watchdogJob = null
            } else {
                finished = null
            }
            moreQueued = queue.isNotEmpty()
        }
        if (finished != null) {
            diag.record(DiagEvent(now(), Subsystem.TTS, DiagCode.TTS_SPOKEN, outcome))
            onCooldownNeeded(300L)
            finished.onDone?.invoke()
        }
        if (!moreQueued) {
            _isSpeaking.value = false
            focus.abandonFocus()
        } else {
            pumpNext()
        }
        // If Samsung/Android TTS service died overnight (watchdog fired), re-bind automatically.
        if (outcome == Outcome.ERROR && finished != null) {
            val oldEngine = synchronized(lock) {
                val e = tts
                tts = null
                e
            }
            try { oldEngine?.shutdown() } catch (_: Exception) { }
            _health.value = TtsHealth.UNINITIALIZED
            initialize()
        }
    }
}

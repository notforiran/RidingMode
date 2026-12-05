package com.ridemode.app.speech

import com.ridemode.app.core.SpeechHypothesis
import org.json.JSONObject

interface SpeechEngine {
    val isReady: Boolean

    /** Loads the offline model. Returns true on success. */
    fun initialize(): Boolean

    /** Updates the closed grammar phrases (must include "[unk]"). Rebuilds recognizer safely. */
    fun setGrammar(phrases: List<String>)

    /** Feeds 16 kHz mono PCM16 audio. Returns true when an utterance boundary is reached. */
    fun acceptWaveform(pcm: ShortArray, length: Int): Boolean

    fun partialResult(): SpeechHypothesis?
    fun finalResult(): SpeechHypothesis?
    fun reset()
    fun release()
}

/** Parses Vosk JSON output (with setWords(true) enabled) into a [SpeechHypothesis]. */
object VoskResultParser {
    fun parseFinal(json: String): SpeechHypothesis? {
        if (json.isBlank()) return null
        return try {
            val obj = JSONObject(json)
            val text = obj.optString("text", "").trim()
            if (text.isEmpty()) return null
            val words = obj.optJSONArray("result")
            if (words == null || words.length() == 0) {
                return SpeechHypothesis(text = text, minWordConfidence = 1.0f, avgWordConfidence = 1.0f)
            }
            var minConf = 1.0f
            var sumConf = 0.0f
            val count = words.length()
            for (i in 0 until count) {
                val conf = words.optJSONObject(i)?.optDouble("conf", 1.0)?.toFloat() ?: 1.0f
                if (conf < minConf) minConf = conf
                sumConf += conf
            }
            SpeechHypothesis(
                text = text,
                minWordConfidence = minConf,
                avgWordConfidence = sumConf / count,
            )
        } catch (_: Exception) {
            null
        }
    }

    fun parsePartial(json: String): SpeechHypothesis? {
        if (json.isBlank()) return null
        return try {
            val text = JSONObject(json).optString("partial", "").trim()
            if (text.isEmpty()) null else SpeechHypothesis(text, 1.0f, 1.0f)
        } catch (_: Exception) {
            null
        }
    }
}

package com.ridemode.app.speech

import android.content.Context
import com.ridemode.app.core.GrammarBuilder
import com.ridemode.app.core.SpeechHypothesis
import com.ridemode.app.diagnostics.DiagCode
import com.ridemode.app.diagnostics.DiagEvent
import com.ridemode.app.diagnostics.DiagSink
import com.ridemode.app.diagnostics.Outcome
import com.ridemode.app.diagnostics.Subsystem
import org.vosk.Model
import org.vosk.Recognizer
import java.io.File
import java.io.FileOutputStream

/**
 * Offline Vosk SpeechEngine. Unpacks the bundled asset model on first run into internal storage
 * and runs closed-grammar recognition with word-level confidence (`setWords(true)`).
 */
class VoskSpeechEngine(
    private val context: Context,
    private val diag: DiagSink,
    private val assetModelDir: String = "vosk-model-small-en-us-0.15",
    private val now: () -> Long = System::currentTimeMillis,
) : SpeechEngine {

    private val lock = Any()
    private var model: Model? = null
    private var recognizer: Recognizer? = null
    private var currentGrammarJson: String = GrammarBuilder.toVoskGrammarJson(listOf("ride", "[unk]"))

    override val isReady: Boolean
        get() = synchronized(lock) { model != null && recognizer != null }

    fun unpackIfNeeded(): File {
        val targetDir = File(context.filesDir, assetModelDir)
        val marker = File(targetDir, ".unpacked_ok")
        if (!marker.exists()) {
            targetDir.deleteRecursively()
            copyAssetDir(assetModelDir, targetDir)
            marker.writeText("ok")
        }
        return targetDir
    }

    override fun initialize(): Boolean {
        synchronized(lock) {
            if (model != null) return true
        }
        return try {
            val targetDir = unpackIfNeeded()
            val loadedModel = Model(targetDir.absolutePath)
            val rec = Recognizer(loadedModel, 16_000f, currentGrammarJson).apply {
                setWords(true)
            }
            synchronized(lock) {
                model = loadedModel
                recognizer = rec
            }
            diag.record(DiagEvent(now(), Subsystem.SPEECH, DiagCode.SPEECH_MODEL_LOAD_OK))
            true
        } catch (_: Exception) {
            diag.record(DiagEvent(now(), Subsystem.SPEECH, DiagCode.SPEECH_MODEL_LOAD_FAILED, Outcome.ERROR))
            release()
            false
        }
    }

    override fun setGrammar(phrases: List<String>) {
        val json = GrammarBuilder.toVoskGrammarJson(phrases)
        synchronized(lock) {
            if (json == currentGrammarJson && recognizer != null) return
            currentGrammarJson = json
            val m = model ?: return
            recognizer?.close()
            recognizer = Recognizer(m, 16_000f, json).apply {
                setWords(true)
            }
        }
    }

    override fun acceptWaveform(pcm: ShortArray, length: Int): Boolean {
        synchronized(lock) {
            val rec = recognizer ?: return false
            return rec.acceptWaveForm(pcm, length)
        }
    }

    override fun partialResult(): SpeechHypothesis? {
        val json = synchronized(lock) { recognizer?.partialResult } ?: return null
        return VoskResultParser.parsePartial(json)
    }

    override fun finalResult(): SpeechHypothesis? {
        val json = synchronized(lock) { recognizer?.result } ?: return null
        return VoskResultParser.parseFinal(json)
    }

    override fun reset() {
        synchronized(lock) {
            recognizer?.reset()
        }
    }

    override fun release() {
        synchronized(lock) {
            try { recognizer?.close() } catch (_: Exception) { }
            recognizer = null
            try { model?.close() } catch (_: Exception) { }
            model = null
        }
    }

    private fun copyAssetDir(assetPath: String, destDir: File) {
        val assets = context.assets
        val entries = assets.list(assetPath) ?: emptyArray()
        if (entries.isEmpty()) {
            destDir.parentFile?.mkdirs()
            assets.open(assetPath).use { input ->
                FileOutputStream(destDir).use { output ->
                    input.copyTo(output)
                }
            }
        } else {
            destDir.mkdirs()
            for (entry in entries) {
                copyAssetDir("$assetPath/$entry", File(destDir, entry))
            }
        }
    }
}

package io.github.mangi.eta.agent.voice.conversation

import android.content.Context
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import io.github.mangi.eta.core.AndroidAgentLogger
import java.util.UUID

/**
 * Android system TextToSpeech, used by the voice conversation only when no Eta speech service is
 * configured or the configured one fails. It never replaces a configured provider.
 */
internal class SystemSpeechFallback(private val context: Context) {
    private val main = Handler(Looper.getMainLooper())
    private var tts: TextToSpeech? = null
    private var ready = false
    private var pending: (() -> Unit)? = null
    private var current: String? = null
    private var onDone: ((Boolean) -> Unit)? = null

    val speaking: Boolean get() = current != null

    /** [onFinished] runs on the main thread with true when the utterance played to the end. */
    fun speak(text: String, onFinished: (Boolean) -> Unit) {
        stop()
        val readable = text.trim().take(MAX_CHARS)
        if (readable.isBlank()) {
            onFinished(false)
            return
        }
        val id = UUID.randomUUID().toString()
        current = id
        onDone = onFinished
        val play = {
            val engine = tts
            if (engine == null || current != id) {
                finish(id, false)
            } else {
                val result = engine.speak(readable, TextToSpeech.QUEUE_FLUSH, Bundle(), id)
                if (result != TextToSpeech.SUCCESS) finish(id, false)
            }
        }
        if (ready) play() else {
            pending = play
            ensureEngine()
        }
    }

    private fun ensureEngine() {
        if (tts != null) return
        tts = TextToSpeech(context.applicationContext) { status ->
            main.post {
                ready = status == TextToSpeech.SUCCESS
                if (!ready) {
                    AndroidAgentLogger.warn("Eta system TTS unavailable: status=$status")
                    // Drop the failed engine so the next reply retries it instead of waiting forever
                    // on an engine that will never become ready.
                    runCatching { tts?.shutdown() }
                    tts = null
                    current?.let { finish(it, false) }
                } else {
                    tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                        override fun onStart(utteranceId: String?) = Unit
                        override fun onDone(utteranceId: String?) { main.post { utteranceId?.let { finish(it, true) } } }
                        @Deprecated("Deprecated in Java")
                        override fun onError(utteranceId: String?) { main.post { utteranceId?.let { finish(it, false) } } }
                        override fun onError(utteranceId: String?, errorCode: Int) {
                            main.post { utteranceId?.let { finish(it, false) } }
                        }
                        override fun onStop(utteranceId: String?, interrupted: Boolean) {
                            main.post { utteranceId?.let { finish(it, false) } }
                        }
                    })
                    pending?.invoke()
                }
                pending = null
            }
        }
    }

    private fun finish(id: String, completed: Boolean) {
        if (current != id) return
        current = null
        val callback = onDone
        onDone = null
        callback?.invoke(completed)
    }

    /** Stops playback without invoking the pending completion callback. */
    fun stop() {
        current = null
        onDone = null
        pending = null
        runCatching { tts?.stop() }
    }

    fun release() {
        stop()
        runCatching { tts?.shutdown() }
        tts = null
        ready = false
    }

    private companion object {
        const val MAX_CHARS = 3_900
    }
}

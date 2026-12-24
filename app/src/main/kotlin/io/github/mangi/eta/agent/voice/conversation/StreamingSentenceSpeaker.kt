package io.github.mangi.eta.agent.voice.conversation

import android.content.Context
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import io.github.mangi.eta.core.AndroidAgentLogger

/**
 * Cuts streamed reply text into sentences: a sentence ends at `.`, `!`, `?`, `؟`, `…`, `。`, `！`, `？`
 * followed by whitespace (so "3.5" or "e.g." mid-word does not split) or at a newline.
 */
internal class SentenceSplitter {
    private val buffer = StringBuilder()

    /** Adds streamed text and returns the sentences it completed. */
    fun append(delta: String): List<String> {
        if (delta.isEmpty()) return emptyList()
        buffer.append(delta)
        val sentences = mutableListOf<String>()
        var start = 0
        var index = 0
        while (index < buffer.length) {
            val c = buffer[index]
            val end = when {
                c == '\n' -> index + 1
                c in TERMINATORS && index + 1 < buffer.length && isBreakAfter(buffer[index + 1]) -> {
                    // Keep runs like "?!" or "..." together with the sentence.
                    var stop = index + 1
                    while (stop < buffer.length && buffer[stop] in TERMINATORS) stop++
                    if (stop < buffer.length && isBreakAfter(buffer[stop])) stop else -1
                }
                c in CJK_TERMINATORS -> index + 1
                else -> -1
            }
            if (end > 0) {
                buffer.substring(start, end).trim().takeIf { it.isNotEmpty() }?.let(sentences::add)
                start = end
                index = end
            } else {
                index++
            }
        }
        if (start > 0) buffer.delete(0, start)
        return sentences
    }

    /** The text left after the last complete sentence (end of the reply). */
    fun flush(): String? {
        val rest = buffer.toString().trim()
        buffer.setLength(0)
        return rest.takeIf { it.isNotEmpty() }
    }

    fun reset() = buffer.setLength(0)

    private fun isBreakAfter(c: Char): Boolean = c.isWhitespace() || c == '"' || c == '\'' || c == '»' || c == ')'

    private companion object {
        val TERMINATORS = setOf('.', '!', '?', '؟', '…')
        val CJK_TERMINATORS = setOf('。', '！', '？')
    }
}

/**
 * Speaks reply sentences as they stream in with Android TextToSpeech (QUEUE_ADD). [stop] is the
 * barge-in: it flushes the queue immediately. [whenIdle] runs once everything queued was spoken.
 */
internal class StreamingSentenceSpeaker(private val context: Context) {
    private val main = Handler(Looper.getMainLooper())
    private var tts: TextToSpeech? = null
    private var ready = false
    private var failed = false
    private val waiting = ArrayDeque<String>()
    private val pendingIds = mutableSetOf<String>()
    private var idleCallback: ((Boolean) -> Unit)? = null
    private var counter = 0L
    private var generation = 0L
    private var spokeAny = false
    private var hadError = false

    /** True when at least one sentence of the current reply was handed to the engine. */
    val startedSpeaking: Boolean get() = spokeAny

    /** The engine could not start; callers fall back to speaking the full reply another way. */
    val unavailable: Boolean get() = failed

    val active: Boolean get() = pendingIds.isNotEmpty() || waiting.isNotEmpty()

    /** Starts a new reply: forgets the previous one without speaking it. */
    fun begin() {
        stop()
        spokeAny = false
        hadError = false
        ensureEngine()
    }

    fun enqueue(sentence: String) {
        val text = sentence.trim()
        if (text.isEmpty() || failed) return
        if (!ready) {
            waiting.addLast(text)
            ensureEngine()
            return
        }
        speakNow(text)
    }

    /** [onDone] (main thread) once the queue drained; true when everything played without error. */
    fun whenIdle(onDone: (Boolean) -> Unit) {
        if (failed || (!active && ready) || (!active && !ready && waiting.isEmpty() && tts == null)) {
            onDone(!failed && !hadError)
            return
        }
        idleCallback = onDone
    }

    /** Barge-in: silences the engine and drops the queue; the idle callback is discarded. */
    fun stop() {
        generation++
        idleCallback = null
        waiting.clear()
        pendingIds.clear()
        runCatching { tts?.stop() }
    }

    fun release() {
        stop()
        runCatching { tts?.shutdown() }
        tts = null
        ready = false
    }

    private fun speakNow(text: String) {
        val engine = tts ?: return
        val id = "eta-stream-${generation}-${counter++}"
        pendingIds += id
        spokeAny = true
        val result = engine.speak(text.take(MAX_CHARS), TextToSpeech.QUEUE_ADD, Bundle(), id)
        if (result != TextToSpeech.SUCCESS) {
            pendingIds -= id
            hadError = true
            checkIdle()
        }
    }

    private fun ensureEngine() {
        if (tts != null || failed) return
        // An engine that never reports back must not hang the conversation.
        main.postDelayed({
            if (!ready && !failed) {
                AndroidAgentLogger.warn("Eta streaming TTS did not start in time")
                failed = true
                runCatching { tts?.shutdown() }
                tts = null
                waiting.clear()
                checkIdle()
            }
        }, ENGINE_START_TIMEOUT_MS)
        tts = TextToSpeech(context.applicationContext) { status ->
            main.post {
                if (failed) return@post
                if (status != TextToSpeech.SUCCESS) {
                    AndroidAgentLogger.warn("Eta streaming TTS unavailable: status=$status")
                    failed = true
                    runCatching { tts?.shutdown() }
                    tts = null
                    waiting.clear()
                    checkIdle()
                    return@post
                }
                ready = true
                tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                    override fun onStart(utteranceId: String?) = Unit
                    override fun onDone(utteranceId: String?) { main.post { finished(utteranceId, true) } }
                    @Deprecated("Deprecated in Java")
                    override fun onError(utteranceId: String?) { main.post { finished(utteranceId, false) } }
                    override fun onError(utteranceId: String?, errorCode: Int) {
                        main.post { finished(utteranceId, false) }
                    }
                    override fun onStop(utteranceId: String?, interrupted: Boolean) {
                        main.post { finished(utteranceId, false) }
                    }
                })
                while (waiting.isNotEmpty()) speakNow(waiting.removeFirst())
                checkIdle()
            }
        }
    }

    private fun finished(id: String?, ok: Boolean) {
        if (id == null || !pendingIds.remove(id)) return
        if (!ok) hadError = true
        checkIdle()
    }

    private fun checkIdle() {
        if (active && !failed) return
        val callback = idleCallback ?: return
        idleCallback = null
        callback(!failed && !hadError)
    }

    private companion object {
        const val MAX_CHARS = 3_900
        const val ENGINE_START_TIMEOUT_MS = 8_000L
    }
}

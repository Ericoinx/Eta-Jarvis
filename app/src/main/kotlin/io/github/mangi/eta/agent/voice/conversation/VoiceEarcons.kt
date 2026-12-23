package io.github.mangi.eta.agent.voice.conversation

import android.media.AudioManager
import android.media.ToneGenerator
import io.github.mangi.eta.core.AndroidAgentLogger

/** Short state tones: listening started, utterance accepted, conversation ended, error. */
internal class VoiceEarcons {
    private var tone: ToneGenerator? = null

    private fun generator(): ToneGenerator? = tone ?: runCatching {
        ToneGenerator(AudioManager.STREAM_SYSTEM, VOLUME)
    }.onFailure {
        AndroidAgentLogger.warn("Eta voice earcon unavailable: type=${it.javaClass.simpleName}")
    }.getOrNull().also { tone = it }

    fun listening() = play(ToneGenerator.TONE_PROP_BEEP, 90)
    fun accepted() = play(ToneGenerator.TONE_PROP_ACK, 120)
    fun ended() = play(ToneGenerator.TONE_PROP_PROMPT, 160)
    fun error() = play(ToneGenerator.TONE_PROP_NACK, 160)

    private fun play(type: Int, durationMs: Int) {
        runCatching { generator()?.startTone(type, durationMs) }
    }

    fun release() {
        runCatching { tone?.release() }
        tone = null
    }

    private companion object {
        const val VOLUME = 55
    }
}

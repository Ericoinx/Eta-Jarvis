package io.github.mangi.eta.agent.voice.conversation

import kotlin.math.log10
import kotlin.math.max
import kotlin.math.sqrt

/**
 * Provider-independent, on-device end-of-speech detector for 16-bit little-endian mono PCM.
 *
 * Works on 20 ms sub-frames with an adaptive noise floor, so it runs in front of any ASR service
 * (file upload, OpenAI-compatible transcription, ...) that has no server-side endpointing.
 * It never decides that the conversation is over; it only reports speech start, end of an
 * utterance after [endSilenceMs] of trailing silence, or that nobody spoke within [noSpeechTimeoutMs].
 */
internal class VoiceActivityDetector(
    private val sampleRate: Int = 16_000,
    private val endSilenceMs: Int,
    private val noSpeechTimeoutMs: Int = 0,
    private val minSpeechMs: Int = 160,
    private val speechMarginDb: Double = 9.0,
    private val absoluteFloorDb: Double = -52.0,
) {
    enum class Event { NONE, SPEECH_STARTED, END_OF_SPEECH, NO_SPEECH_TIMEOUT }

    private val frameSamples = sampleRate * FRAME_MS / 1000
    private val pending = ShortArray(frameSamples)
    private var pendingCount = 0
    private var noiseDb = Double.NaN
    private var elapsedMs = 0L
    private var voicedRunMs = 0
    private var silenceRunMs = 0
    private var finished = false

    /** True once a real utterance started (sustained energy above the noise floor). */
    var speechDetected: Boolean = false
        private set

    /** Milliseconds of audio (from the first byte) at which speech started, or -1. */
    var speechStartMs: Long = -1L
        private set

    val processedMs: Long get() = elapsedMs

    fun accept(pcm: ByteArray, length: Int = pcm.size): Event {
        if (finished) return Event.NONE
        var result = Event.NONE
        var index = 0
        while (index + 1 < length) {
            val sample = ((pcm[index].toInt() and 0xFF) or (pcm[index + 1].toInt() shl 8)).toShort()
            pending[pendingCount++] = sample
            index += 2
            if (pendingCount == frameSamples) {
                pendingCount = 0
                val event = frame(pending)
                if (event != Event.NONE) {
                    result = event
                    if (event == Event.END_OF_SPEECH || event == Event.NO_SPEECH_TIMEOUT) {
                        finished = true
                        return result
                    }
                }
            }
        }
        return result
    }

    private fun frame(samples: ShortArray): Event {
        elapsedMs += FRAME_MS
        var energy = 0.0
        for (value in samples) energy += value.toDouble() * value.toDouble()
        val rms = sqrt(energy / samples.size)
        val db = if (rms < 1.0) -96.0 else 20.0 * log10(rms / 32768.0)
        if (noiseDb.isNaN()) noiseDb = db
        val threshold = max(noiseDb + speechMarginDb, absoluteFloorDb)
        val voiced = db > threshold
        if (!voiced) {
            // Track the floor quickly downwards and slowly upwards so speech never becomes "noise".
            noiseDb = if (db < noiseDb) noiseDb * 0.6 + db * 0.4 else noiseDb * 0.97 + db * 0.03
        }
        if (!speechDetected) {
            voicedRunMs = if (voiced) voicedRunMs + FRAME_MS else max(0, voicedRunMs - FRAME_MS)
            if (voicedRunMs >= minSpeechMs) {
                speechDetected = true
                speechStartMs = (elapsedMs - voicedRunMs - FRAME_MS).coerceAtLeast(0L)
                silenceRunMs = 0
                return Event.SPEECH_STARTED
            }
            // Never restart the microphone while a word may be starting (it would clip it).
            if (noSpeechTimeoutMs > 0 && elapsedMs >= noSpeechTimeoutMs && voicedRunMs == 0) {
                return Event.NO_SPEECH_TIMEOUT
            }
            return Event.NONE
        }
        silenceRunMs = if (voiced) 0 else silenceRunMs + FRAME_MS
        return if (endSilenceMs > 0 && silenceRunMs >= endSilenceMs) Event.END_OF_SPEECH else Event.NONE
    }

    companion object {
        const val FRAME_MS = 20
    }
}

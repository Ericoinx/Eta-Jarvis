package io.github.mangi.eta.agent.voice.conversation

import java.util.Random
import kotlin.math.PI
import kotlin.math.sin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** Synthetic 16 kHz PCM: room noise, "speech" (voiced harmonics with syllable envelope), pauses. */
class VoiceActivityDetectorTest {
    private val rate = 16_000
    private val random = Random(7)

    private fun noise(ms: Int, amplitude: Double = 120.0): ShortArray =
        ShortArray(rate * ms / 1000) { (random.nextGaussian() * amplitude).toInt().toShort() }

    private fun speech(ms: Int, amplitude: Double = 6_000.0): ShortArray {
        val n = rate * ms / 1000
        return ShortArray(n) { i ->
            val t = i.toDouble() / rate
            val envelope = 0.55 + 0.45 * sin(2 * PI * 4.0 * t) // ~4 syllables per second
            val voiced = sin(2 * PI * 180 * t) + 0.5 * sin(2 * PI * 360 * t) + 0.25 * sin(2 * PI * 720 * t)
            (amplitude * envelope * voiced / 1.75 + random.nextGaussian() * 120).toInt().coerceIn(-32768, 32767).toShort()
        }
    }

    private fun bytes(vararg parts: ShortArray): ByteArray {
        val total = parts.sumOf { it.size }
        val out = ByteArray(total * 2)
        var i = 0
        for (part in parts) for (s in part) {
            out[i++] = (s.toInt() and 0xFF).toByte()
            out[i++] = (s.toInt() shr 8 and 0xFF).toByte()
        }
        return out
    }

    /** Feeds the recorder-sized (200 ms) chunks and returns (event, ms at which it fired). */
    private fun run(vad: VoiceActivityDetector, pcm: ByteArray): List<Pair<VoiceActivityDetector.Event, Long>> {
        val events = mutableListOf<Pair<VoiceActivityDetector.Event, Long>>()
        var offset = 0
        while (offset < pcm.size) {
            val end = minOf(pcm.size, offset + 6_400)
            val event = vad.accept(pcm.copyOfRange(offset, end))
            if (event != VoiceActivityDetector.Event.NONE) events += event to vad.processedMs
            offset = end
        }
        return events
    }

    @Test
    fun detectsSpeechThenEndOfSpeechAfterTrailingSilence() {
        val vad = VoiceActivityDetector(endSilenceMs = 1_000)
        val events = run(vad, bytes(noise(800), speech(1_600), noise(2_000)))
        assertEquals(VoiceActivityDetector.Event.SPEECH_STARTED, events.first().first)
        val end = events.first { it.first == VoiceActivityDetector.Event.END_OF_SPEECH }
        // Speech ends at 2400 ms; end-of-speech must come about 1 s later, never during speech.
        assertTrue("end at ${end.second}", end.second in 3_300L..3_700L)
        assertTrue(vad.speechStartMs in 600L..1_000L)
    }

    @Test
    fun shortPausesInsideAnUtteranceDoNotEndIt() {
        val vad = VoiceActivityDetector(endSilenceMs = 1_200)
        val events = run(vad, bytes(noise(500), speech(900), noise(500), speech(900), noise(400), speech(700), noise(1_800)))
        val ends = events.filter { it.first == VoiceActivityDetector.Event.END_OF_SPEECH }
        assertEquals(1, ends.size)
        // Last speech ends at 3900 ms -> end of speech ~5100 ms.
        assertTrue("end at ${ends[0].second}", ends[0].second >= 4_900L)
    }

    @Test
    fun silenceOnlyReportsNoSpeechTimeoutAndNeverEndOfSpeech() {
        val vad = VoiceActivityDetector(endSilenceMs = 1_000, noSpeechTimeoutMs = 3_000)
        val events = run(vad, bytes(noise(5_000, amplitude = 300.0)))
        assertEquals(listOf(VoiceActivityDetector.Event.NO_SPEECH_TIMEOUT), events.map { it.first })
        assertTrue(events[0].second in 3_000L..3_200L)
        assertFalse(vad.speechDetected)
    }

    @Test
    fun adaptsToLouderSteadyNoise() {
        val vad = VoiceActivityDetector(endSilenceMs = 800)
        // Fan-like steady noise at ~-40 dBFS, then louder speech, then the same noise again.
        val events = run(vad, bytes(noise(1_000, 330.0), speech(1_200, 9_000.0), noise(1_500, 330.0)))
        assertEquals(VoiceActivityDetector.Event.SPEECH_STARTED, events.first().first)
        assertTrue(events.any { it.first == VoiceActivityDetector.Event.END_OF_SPEECH })
    }

    @Test
    fun clickOrShortBlipIsNotSpeech() {
        val vad = VoiceActivityDetector(endSilenceMs = 800, noSpeechTimeoutMs = 2_000)
        val events = run(vad, bytes(noise(500), speech(60), noise(2_000)))
        assertFalse(vad.speechDetected)
        assertEquals(VoiceActivityDetector.Event.NO_SPEECH_TIMEOUT, events.single().first)
    }

    @Test
    fun collectorStopsRecorderAtEndpointAndTrimsLeadingSilence() = runBlocking {
        val pcm = bytes(noise(2_000), speech(1_000), noise(1_500), speech(500))
        val frames = Channel<ByteArray>(Channel.UNLIMITED)
        var stoppedAtBytes = -1
        var sent = 0
        val producer = launch {
            var offset = 0
            while (offset < pcm.size && stoppedAtBytes < 0) {
                val end = minOf(pcm.size, offset + 6_400)
                frames.send(pcm.copyOfRange(offset, end))
                sent = end
                offset = end
                kotlinx.coroutines.yield()
            }
            frames.close()
        }
        val wav = collectEndpointedSpeech(
            frames = frames,
            vad = VoiceActivityDetector(endSilenceMs = 1_000),
            onEndpoint = { stoppedAtBytes = sent },
        )
        producer.join()
        assertTrue("endpoint fired", stoppedAtBytes > 0)
        // Recorder stopped before the second utterance (starts at 4500 ms = 144000 bytes).
        assertTrue("stopped at $stoppedAtBytes", stoppedAtBytes <= 4_500 * 32)
        // WAV keeps 300 ms pre-roll instead of the 2 s of leading silence.
        val audioBytes = wav.size - 44
        assertTrue("audio bytes $audioBytes", audioBytes <= stoppedAtBytes + 6_400 - 1_500 * 32)
    }

    @Test
    fun collectorRejectsPureSilenceWithoutCallingAsr() = runBlocking {
        val frames = Channel<ByteArray>(Channel.UNLIMITED)
        val pcm = bytes(noise(4_000))
        var offset = 0
        while (offset < pcm.size) {
            val end = minOf(pcm.size, offset + 6_400)
            frames.send(pcm.copyOfRange(offset, end)); offset = end
        }
        frames.close()
        try {
            collectEndpointedSpeech(frames, VoiceActivityDetector(endSilenceMs = 1_000, noSpeechTimeoutMs = 3_000), onEndpoint = {})
            fail("silence must not produce audio for ASR")
        } catch (failure: io.github.mangi.eta.agent.voice.audio.SpeechFailure) {
            assertEquals(io.github.mangi.eta.agent.voice.audio.SpeechErrorCode.NO_SPEECH, failure.code)
        }
    }
}

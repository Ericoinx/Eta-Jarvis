package io.github.mangi.eta.agent.voice.conversation

import io.github.mangi.eta.R
import io.github.mangi.eta.agent.voice.audio.SpeechErrorCode
import io.github.mangi.eta.agent.voice.audio.SpeechFailure
import io.github.mangi.eta.agent.voice.audio.SpeechRecorder
import io.github.mangi.eta.agent.voice.audio.pcmToWav
import io.github.mangi.eta.core.AndroidAgentLogger
import io.github.mangi.eta.core.AppStrings
import java.io.ByteArrayOutputStream
import kotlinx.coroutines.channels.ReceiveChannel

/**
 * Collects microphone PCM for upload-style ASR while [vad] watches for the end of the utterance.
 * On end of speech (or when nobody spoke before the timeout) [onEndpoint] stops the recorder.
 * Leading silence before the utterance is trimmed to [preRollMs]; pure silence never reaches ASR.
 */
internal suspend fun collectEndpointedSpeech(
    frames: ReceiveChannel<ByteArray>,
    vad: VoiceActivityDetector,
    onEndpoint: () -> Unit,
    onSpeechStarted: () -> Unit = {},
    preRollMs: Int = 300,
): ByteArray {
    val out = ByteArrayOutputStream()
    var endpointed = false
    for (frame in frames) {
        if (out.size() + frame.size > SpeechRecorder.MAX_BYTES) break
        out.write(frame)
        if (endpointed) continue
        when (vad.accept(frame)) {
            VoiceActivityDetector.Event.SPEECH_STARTED -> onSpeechStarted()
            VoiceActivityDetector.Event.END_OF_SPEECH,
            VoiceActivityDetector.Event.NO_SPEECH_TIMEOUT -> {
                endpointed = true
                onEndpoint()
            }
            VoiceActivityDetector.Event.NONE -> Unit
        }
    }
    if (!vad.speechDetected) {
        throw SpeechFailure(
            SpeechErrorCode.NO_SPEECH,
            AppStrings.get(R.string.voice_i18n_no_speech_recognized, "No speech was recognized. Please try again."),
        )
    }
    val pcm = out.toByteArray()
    val bytesPerMs = SpeechRecorder.RATE * 2 / 1000
    val start = ((vad.speechStartMs - preRollMs).coerceAtLeast(0L) * bytesPerMs).toInt()
        .coerceIn(0, pcm.size) and 1.inv()
    // Logging is best-effort: plain JVM unit tests have no android.util.Log.
    runCatching {
        AndroidAgentLogger.info(
            "Eta voice VAD endpoint: audioMs=${pcm.size / bytesPerMs} speechStartMs=${vad.speechStartMs} " +
                "trimmedMs=${start / bytesPerMs} endpointed=$endpointed",
        )
    }
    return pcmToWav(if (start == 0) pcm else pcm.copyOfRange(start, pcm.size))
}

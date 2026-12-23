package io.github.mangi.eta.agent.voice.conversation

import android.content.Context
import io.github.mangi.eta.BuildConfig
import io.github.mangi.eta.agent.voice.audio.SpeechAudioCapture
import io.github.mangi.eta.agent.voice.audio.SpeechRecorder
import io.github.mangi.eta.core.AndroidAgentLogger
import java.io.File
import java.util.Random
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.sqrt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/**
 * Debug builds only: a synthetic microphone for emulators without audio input. Enabled when
 * `files/voice-test/enabled` exists in the app external files dir; each .pcm file in `queue`
 * (16 kHz mono s16le) is "spoken" once in real time, otherwise it produces low room noise.
 * Release builds never use it (BuildConfig.DEBUG is false and R8 removes the branch).
 */
internal object DebugVoiceInput {
    fun recorderOrNull(context: Context): SpeechAudioCapture? {
        if (!BuildConfig.DEBUG) return null
        val root = context.getExternalFilesDir(null)?.resolve("voice-test") ?: return null
        if (!File(root, "enabled").exists()) return null
        return SyntheticRecorder(File(root, "queue"))
    }

    private class SyntheticRecorder(private val queue: File) : SpeechAudioCapture {
        override val frames = Channel<ByteArray>(10)
        private val finishing = AtomicBoolean(false)
        private val random = Random()

        override suspend fun record(onReady: () -> Unit, onLevel: (Float) -> Unit) = withContext(Dispatchers.IO) {
            val next = queue.listFiles { file -> file.name.endsWith(".pcm") }?.minByOrNull { it.name }
            // Half a second of room noise, the queued utterance, then noise until stopped.
            val speech = next?.readBytes()?.also { next.delete() }
            AndroidAgentLogger.info("Eta debug voice input: utterance=${next?.name ?: "none"} bytes=${speech?.size ?: 0}")
            onReady()
            var sent = 0
            val lead = SpeechRecorder.RATE * 2 / 2
            try {
                while (!finishing.get() && sent < SpeechRecorder.MAX_BYTES) {
                    val frame = ByteArray(SpeechRecorder.FRAME_BYTES)
                    for (i in frame.indices step 2) {
                        val position = sent + i - lead
                        val sample = if (speech != null && position >= 0 && position + 1 < speech.size) {
                            ((speech[position].toInt() and 0xFF) or (speech[position + 1].toInt() shl 8))
                        } else {
                            (random.nextGaussian() * 60).toInt()
                        }
                        frame[i] = (sample and 0xFF).toByte()
                        frame[i + 1] = (sample shr 8 and 0xFF).toByte()
                    }
                    if (frames.trySend(frame).isFailure) break
                    sent += frame.size
                    var energy = 0.0
                    for (i in frame.indices step 2) {
                        val s = ((frame[i].toInt() and 0xFF) or (frame[i + 1].toInt() shl 8)).toShort().toDouble()
                        energy += s * s
                    }
                    onLevel((sqrt(energy / (frame.size / 2)) / 4000).toFloat().coerceIn(0f, 1f))
                    delay(FRAME_MS)
                }
            } finally {
                frames.close()
            }
        }

        override fun finish() { finishing.set(true) }
        override fun cancel() { finish(); frames.cancel() }
    }

    private const val FRAME_MS = 200L
}

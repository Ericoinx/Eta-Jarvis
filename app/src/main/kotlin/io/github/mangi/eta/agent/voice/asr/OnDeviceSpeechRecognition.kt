package io.github.mangi.eta.agent.voice.asr

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import io.github.mangi.eta.agent.voice.audio.SpeechErrorCode
import io.github.mangi.eta.agent.voice.audio.SpeechFailure
import io.github.mangi.eta.core.AndroidAgentLogger
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext

/**
 * Voice conversation speech-to-text with Android's SpeechRecognizer, preferring on-device / offline
 * recognition, so the text goes straight to the model with no upload-and-transcribe request.
 *
 * The on-device recognizer ([SpeechRecognizer.createOnDeviceSpeechRecognizer]) is tried first; when it
 * is missing or lacks the language, the system recognition service is used with
 * [RecognizerIntent.EXTRA_PREFER_OFFLINE].
 */
internal object OnDeviceSpeechRecognition {
    /** End-of-speech silence for a conversation turn. */
    const val END_SILENCE_MS = 700

    @Volatile private var onDeviceUnusable = false

    fun isAvailable(context: Context): Boolean {
        val app = context.applicationContext
        return (!onDeviceUnusable && SpeechRecognizer.isOnDeviceRecognitionAvailable(app)) ||
            SystemSpeechRecognizer.resolveExternalService(app) != null
    }

    internal fun intent(language: String, silenceMs: Int = END_SILENCE_MS): Intent =
        Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, silenceMs.toLong())
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, silenceMs.toLong())
            if (language.isNotBlank()) {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, language)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, language)
            }
        }

    /**
     * Listens for one utterance and returns its text. [onReady] when the microphone is open,
     * [onLevel] 0..1, [onEndOfSpeech] when the user stopped talking, [onPartial] for live text.
     */
    suspend fun recognize(
        context: Context,
        language: String,
        onReady: () -> Unit,
        onLevel: (Float) -> Unit,
        onEndOfSpeech: () -> Unit,
        onPartial: (String) -> Unit,
    ): String = withContext(Dispatchers.Main.immediate) {
        suspendCancellableCoroutine { continuation ->
            val app = context.applicationContext
            var recognizer: SpeechRecognizer? = null
            var heardSpeech = false
            var usingOnDevice = false

            fun release() {
                runCatching { recognizer?.cancel() }
                runCatching { recognizer?.destroy() }
                recognizer = null
            }

            fun finish(result: Result<String>) {
                release()
                if (!continuation.isActive) return
                result.fold({ continuation.resume(it) }, { continuation.resumeWithException(it) })
            }

            lateinit var start: (Boolean) -> Unit
            val listener = object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) = onReady()
                override fun onBeginningOfSpeech() { heardSpeech = true }
                override fun onRmsChanged(rmsdB: Float) = onLevel(((rmsdB + 2f) / 12f).coerceIn(0f, 1f))
                override fun onBufferReceived(buffer: ByteArray?) = Unit
                override fun onEndOfSpeech() = onEndOfSpeech()
                override fun onEvent(eventType: Int, params: Bundle?) = Unit

                override fun onPartialResults(partialResults: Bundle?) {
                    partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        ?.firstOrNull()?.takeIf { it.isNotBlank() }?.let(onPartial)
                }

                override fun onResults(results: Bundle?) {
                    val text = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        ?.firstOrNull().orEmpty().trim()
                    if (text.isEmpty()) {
                        finish(Result.failure(SpeechFailure(SpeechErrorCode.NO_SPEECH, "No speech was recognized.")))
                    } else {
                        finish(Result.success(text))
                    }
                }

                override fun onError(error: Int) {
                    if (usingOnDevice && !heardSpeech && error in ON_DEVICE_FALLBACK_ERRORS) {
                        // On-device model missing or without this language: use the system service.
                        AndroidAgentLogger.warn("Eta on-device speech recognizer unusable error=$error; using system service")
                        onDeviceUnusable = true
                        release()
                        start(false)
                        return
                    }
                    finish(Result.failure(failure(error)))
                }
            }

            start = { onDevice ->
                val created = if (onDevice) {
                    SpeechRecognizer.createOnDeviceSpeechRecognizer(app)
                } else {
                    SystemSpeechRecognizer.resolveExternalService(app)?.let { SpeechRecognizer.createSpeechRecognizer(app, it) }
                }
                if (created == null) {
                    finish(
                        Result.failure(
                            SpeechFailure(
                                SpeechErrorCode.CONFIGURATION,
                                "No speech recognizer on this device. Install a speech service or turn on " +
                                    "\"Send audio directly to model\" for this model.",
                            ),
                        ),
                    )
                } else {
                    usingOnDevice = onDevice
                    recognizer = created
                    created.setRecognitionListener(listener)
                    created.startListening(intent(language))
                }
            }

            continuation.invokeOnCancellation {
                // Cancellation arrives on any thread; recognizer calls must stay on the main thread.
                android.os.Handler(android.os.Looper.getMainLooper()).post { release() }
            }
            start(!onDeviceUnusable && SpeechRecognizer.isOnDeviceRecognitionAvailable(app))
        }
    }

    internal fun failure(error: Int): SpeechFailure = when (error) {
        SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT ->
            SpeechFailure(SpeechErrorCode.NO_SPEECH, "No speech was recognized.")
        SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS ->
            SpeechFailure(SpeechErrorCode.PERMISSION, "Allow Eta to use the microphone.")
        SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_NETWORK_TIMEOUT ->
            SpeechFailure(SpeechErrorCode.NETWORK, "Speech recognizer network error.")
        SpeechRecognizer.ERROR_AUDIO -> SpeechFailure(SpeechErrorCode.AUDIO, "Microphone error.")
        SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED, SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE ->
            SpeechFailure(SpeechErrorCode.CONFIGURATION, "The speech recognizer does not support this language.")
        else -> SpeechFailure(SpeechErrorCode.SERVER, "Speech recognizer error ($error).")
    }

    private val ON_DEVICE_FALLBACK_ERRORS = setOf(
        SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED,
        SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE,
        SpeechRecognizer.ERROR_CLIENT,
        SpeechRecognizer.ERROR_SERVER_DISCONNECTED,
        SpeechRecognizer.ERROR_SERVER,
        SpeechRecognizer.ERROR_CANNOT_CHECK_SUPPORT,
    )
}

package io.github.mangi.eta.agent.voice.conversation

import android.content.Context
import io.github.mangi.eta.agent.model.provider.AgentModelClient
import io.github.mangi.eta.data.model.GeminiEndpointMode
import io.github.mangi.eta.data.model.OpenAiEndpointMode
import io.github.mangi.eta.data.model.ProviderTypes
import java.io.File
import java.util.Locale
import java.util.UUID

/**
 * One-step voice turns: the recorded utterance (WAV) goes to the chat model together with the live
 * frame, without a separate transcription request. Files live in app-private storage only for the
 * run that uses them.
 */
internal object VoiceTurnAudio {
    private const val DIRECTORY = "voice_turn_audio"

    private fun directory(context: Context): File =
        File(context.applicationContext.filesDir, DIRECTORY).apply { mkdirs() }

    fun write(context: Context, wav: ByteArray): String {
        val target = File(directory(context), "turn-${UUID.randomUUID()}.wav")
        target.writeBytes(wav)
        return target.absolutePath
    }

    /** The path only when it is an existing file inside the app's voice-turn directory. */
    fun validatedPath(context: Context, path: String?): String? {
        if (path.isNullOrBlank()) return null
        val file = runCatching { File(path).canonicalFile }.getOrNull() ?: return null
        val root = runCatching { directory(context).canonicalFile }.getOrNull() ?: return null
        return file.absolutePath.takeIf { file.parentFile == root && file.isFile }
    }

    fun delete(path: String?) {
        if (!path.isNullOrBlank()) runCatching { File(path).delete() }
    }

    fun clear(context: Context) {
        runCatching { directory(context).listFiles()?.forEach { it.delete() } }
    }
}

/**
 * Per provider/model switch "Send audio directly to model". Unset means the default for the model:
 * on for models known to take audio in chat (Gemini, gpt-4o-audio / gpt-audio), off otherwise.
 */
internal object ModelAudioInputPrefs {
    private const val PREFERENCES = "eta_model_audio_input"

    private fun key(providerId: String, modelId: String) = "$providerId\u0001$modelId"

    fun defaultFor(modelId: String): Boolean {
        val id = modelId.lowercase(Locale.ROOT)
        return "gemini" in id || "gpt-4o-audio" in id || "gpt-audio" in id || "-audio-preview" in id
    }

    /** Whether the provider protocol can carry an audio part at all. */
    fun protocolSupportsAudio(providerType: String, openAiEndpointMode: String, geminiEndpointMode: String): Boolean =
        when (providerType) {
            ProviderTypes.OPENAI_COMPATIBLE -> openAiEndpointMode == OpenAiEndpointMode.CHAT_COMPLETIONS
            ProviderTypes.GEMINI -> GeminiEndpointMode.normalize(geminiEndpointMode) != GeminiEndpointMode.AI_STUDIO
            else -> false
        }

    fun stored(context: Context, providerId: String, modelId: String): Boolean? {
        val prefs = context.applicationContext.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
        val k = key(providerId, modelId)
        return if (prefs.contains(k)) prefs.getBoolean(k, false) else null
    }

    fun isEnabled(context: Context, providerId: String, modelId: String): Boolean =
        stored(context, providerId, modelId) ?: defaultFor(modelId)

    fun set(context: Context, providerId: String, modelId: String, enabled: Boolean) {
        context.applicationContext.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
            .edit().putBoolean(key(providerId, modelId), enabled).apply()
    }

    /** True when a voice turn for [config] should send the recorded audio straight to the model. */
    fun sendsAudio(context: Context, config: AgentModelClient.ModelConfig): Boolean =
        protocolSupportsAudio(config.providerType, config.openAiEndpointMode, config.geminiEndpointMode) &&
            isEnabled(context, config.providerId, config.model)
}

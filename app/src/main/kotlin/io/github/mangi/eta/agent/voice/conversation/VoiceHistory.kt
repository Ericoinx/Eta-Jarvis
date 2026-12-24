package io.github.mangi.eta.agent.voice.conversation

import io.github.mangi.eta.agent.model.AgentConversationCodec
import io.github.mangi.eta.agent.model.AssistantScreenContextProjection
import io.github.mangi.eta.agent.model.provider.AgentModelClient
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener

/**
 * Voice conversation history is text only: every earlier turn's screenshot (or audio) is replaced by
 * a short "[screenshot omitted]" note, so each request carries just the newest frame of its own turn.
 */
internal object VoiceHistory {
    private val MEDIA_TYPES = setOf("image_url", "input_image", "image", "input_audio", "audio")
    private const val OMITTED = AssistantScreenContextProjection.SCREENSHOT_OMITTED

    fun textOnly(history: List<AgentModelClient.ConversationMessage>): List<AgentModelClient.ConversationMessage> {
        var changed = false
        val result = history.map { message ->
            val cleaned = clean(message)
            if (cleaned != message) changed = true
            cleaned
        }
        return if (changed) result else history
    }

    private fun clean(message: AgentModelClient.ConversationMessage): AgentModelClient.ConversationMessage {
        val content = message.content.replace(AgentConversationCodec.IMAGE_OMITTED_TEXT, OMITTED)
        val contentJson = if (message.contentJson.isBlank()) message.contentJson else cleanJson(message.contentJson)
        return if (content == message.content && contentJson == message.contentJson) message
        else message.copy(content = content, contentJson = contentJson)
    }

    private fun cleanJson(raw: String): String {
        val parsed = runCatching { JSONTokener(raw).nextValue() }.getOrNull() as? JSONArray ?: return raw
        val target = JSONArray()
        var omitted = false
        var modified = false
        for (index in 0 until parsed.length()) {
            val item = parsed.optJSONObject(index)
            if (item == null) {
                target.put(parsed.opt(index))
                continue
            }
            val type = item.optString("type")
            val text = item.optString("text")
            when {
                type in MEDIA_TYPES || item.has("image_url") || item.has("input_audio") -> {
                    modified = true
                    if (!omitted) target.put(JSONObject().put("type", "text").put("text", OMITTED))
                    omitted = true
                }
                text == AgentConversationCodec.IMAGE_OMITTED_TEXT || text == OMITTED -> {
                    modified = modified || text != OMITTED
                    if (!omitted) target.put(JSONObject().put("type", "text").put("text", OMITTED))
                    else modified = true
                    omitted = true
                }
                else -> target.put(item)
            }
        }
        return if (modified) target.toString() else raw
    }
}

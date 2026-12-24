package io.github.mangi.eta.agent.voice.conversation

import io.github.mangi.eta.agent.model.AgentConversationCodec
import io.github.mangi.eta.agent.model.AgentMessage
import io.github.mangi.eta.agent.model.AgentUserContentPart
import io.github.mangi.eta.agent.model.AssistantScreenContextProjection
import io.github.mangi.eta.agent.model.provider.AgentModelClient
import io.github.mangi.eta.data.model.OpenAiEndpointMode
import io.github.mangi.eta.data.model.ProviderTypes
import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VoiceTurnPipelineTest {
    @Test
    fun splitsStreamedTextIntoSentences() {
        val splitter = SentenceSplitter()
        assertEquals(emptyList<String>(), splitter.append("Hello there"))
        assertEquals(listOf("Hello there."), splitter.append(". Version 3.5 is "))
        assertEquals(listOf("Version 3.5 is out!", "Really?!"), splitter.append("out! Really?! "))
        assertEquals(listOf("سلام؟"), splitter.append("سلام؟ "))
        assertNull(splitter.flush())
        assertEquals(listOf("Line one"), splitter.append("Line one\nrest"))
        assertEquals("rest", splitter.flush())
        assertNull(splitter.flush())
    }

    @Test
    fun persianQuestionMarkEndsASentence() {
        val splitter = SentenceSplitter()
        assertEquals(listOf("حالت چطوره؟"), splitter.append("حالت چطوره؟ خوبم."))
        assertEquals("خوبم.", splitter.flush())
    }

    @Test
    fun historyKeepsTextOnly() {
        val history = listOf(
            AgentModelClient.ConversationMessage(
                role = "user",
                contentJson = JSONArray()
                    .put(org.json.JSONObject().put("type", "text").put("text", "what is this"))
                    .put(org.json.JSONObject().put("type", "image_url").put("image_url", org.json.JSONObject().put("url", "data:image/jpeg;base64,AAA")))
                    .put(org.json.JSONObject().put("type", "text").put("text", AgentConversationCodec.IMAGE_OMITTED_TEXT))
                    .toString(),
            ),
            AgentModelClient.ConversationMessage(role = "assistant", content = "A settings page."),
        )
        val cleaned = VoiceHistory.textOnly(history)
        val parts = JSONArray(cleaned[0].contentJson)
        assertEquals(2, parts.length())
        assertEquals("what is this", parts.getJSONObject(0).getString("text"))
        assertEquals(AssistantScreenContextProjection.SCREENSHOT_OMITTED, parts.getJSONObject(1).getString("text"))
        assertFalse(cleaned[0].contentJson.contains("base64"))
        assertEquals(history[1], cleaned[1])
    }

    @Test
    fun assistantRunsSendOnlyTheNewestScreenshot() {
        val wake = AssistantScreenContextProjection.attach(
            AgentMessage.user("open it", listOf(AgentModelClient.ModelImage("data:image/jpeg;base64,AAA", "image/jpeg", 3))),
            "screen",
        )
        val observation = AgentMessage.user(
            "Latest observation",
            listOf(AgentModelClient.ModelImage("data:image/jpeg;base64,BBB", "image/jpeg", 3)),
        )
        val result = AssistantScreenContextProjection.latestScreenOnly(listOf(wake, observation))
        val first = result[0] as AgentMessage.User
        assertTrue(first.parts.none { it is AgentUserContentPart.Image })
        assertTrue(first.parts.any { it is AgentUserContentPart.Text && it.text == AssistantScreenContextProjection.SCREENSHOT_OMITTED })
        assertEquals(1, (result[1] as AgentMessage.User).parts.count { it is AgentUserContentPart.Image })
        // Ordinary chats (no assistant screen context) keep every image.
        val plain = listOf(AgentMessage.user("a", listOf(AgentModelClient.ModelImage("data:image/png;base64,A", "image/png", 1))), observation)
        assertEquals(plain, AssistantScreenContextProjection.latestScreenOnly(plain))
    }

    @Test
    fun audioIsOnByDefaultOnlyForKnownAudioModels() {
        assertTrue(ModelAudioInputPrefs.defaultFor("google/gemini-3.1-flash-lite-preview"))
        assertTrue(ModelAudioInputPrefs.defaultFor("gpt-4o-audio-preview"))
        assertFalse(ModelAudioInputPrefs.defaultFor("anthropic/claude-sonnet-5@default"))
        assertFalse(ModelAudioInputPrefs.defaultFor("openai/gpt-oss-120b"))
        assertTrue(ModelAudioInputPrefs.protocolSupportsAudio(ProviderTypes.OPENAI_COMPATIBLE, OpenAiEndpointMode.CHAT_COMPLETIONS, ""))
        assertFalse(ModelAudioInputPrefs.protocolSupportsAudio(ProviderTypes.OPENAI_COMPATIBLE, OpenAiEndpointMode.RESPONSES, ""))
        assertFalse(ModelAudioInputPrefs.protocolSupportsAudio(ProviderTypes.ANTHROPIC, "", ""))
    }
}

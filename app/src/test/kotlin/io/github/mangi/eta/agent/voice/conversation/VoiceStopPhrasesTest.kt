package io.github.mangi.eta.agent.voice.conversation

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VoiceStopPhrasesTest {
    @Test
    fun shortStopUtterancesEndTheConversation() {
        listOf("Stop", "stop.", "OK, stop!", "Goodbye", "bye bye", "That's all.", "that’s all", "exit please",
            "Eta, stop listening", "end conversation", "بسه", "خداحافظ.", "تمام", "تمومش کن").forEach {
            assertTrue(it, VoiceStopPhrases.matches(it))
        }
    }

    @Test
    fun requestsThatMerelyContainAStopWordContinue() {
        listOf("stop the timer", "don't stop the music", "open the bus stop map", "say goodbye to my mom on WhatsApp",
            "what's on the screen", "", "   ", "تایمر را متوقف کن").forEach {
            assertFalse(it, VoiceStopPhrases.matches(it))
        }
    }
}

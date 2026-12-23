package io.github.mangi.eta.agent.voice.conversation

import java.util.Locale

/**
 * Explicit, spoken way to end a voice conversation. Only a short utterance that consists of a
 * stop phrase counts, so "stop the timer" or "don't stop the music" is still a normal request.
 */
internal object VoiceStopPhrases {
    val phrases: List<String> = listOf(
        "stop", "stop listening", "stop conversation", "end conversation", "exit", "quit",
        "goodbye", "bye", "bye bye", "that's all", "that is all", "thats all", "thank you that's all",
        "cancel conversation", "close", "be quiet", "never mind",
        // Persian
        "تمام", "تموم", "بسه", "کافیه", "خداحافظ", "خدانگهدار", "خاموش شو", "توقف", "تمومش کن", "خروج",
    )

    private val normalizedPhrases = phrases.map(::normalize).toSet()

    fun matches(transcript: String): Boolean {
        val text = normalize(transcript)
        if (text.isEmpty() || text.length > MAX_LENGTH) return false
        if (text in normalizedPhrases) return true
        // Allow a polite prefix/suffix such as "ok stop" or "stop please" / "eta goodbye".
        val stripped = text.split(' ')
            .filterNot { it in FILLERS }
            .joinToString(" ")
        return stripped in normalizedPhrases
    }

    private fun normalize(value: String): String = value
        .lowercase(Locale.ROOT)
        .replace('’', '\'')
        .replace(Regex("[\\p{Punct}&&[^']]|[،؛؟!。！？，]"), " ")
        .replace('ي', 'ی').replace('ك', 'ک')
        .trim()
        .replace(Regex("\\s+"), " ")

    private val FILLERS = setOf("ok", "okay", "please", "eta", "hey", "now", "thanks", "thank", "you", "لطفا", "دیگه", "مرسی")
    private const val MAX_LENGTH = 40
}

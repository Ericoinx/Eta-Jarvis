package io.github.mangi.eta.agent.voice.conversation

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** What the continuous voice conversation is doing; drives the floating cursor animation. */
internal enum class VoiceStage { IDLE, LISTENING, RECOGNIZING, THINKING, SPEAKING, PAUSED, ERROR }

/**
 * Process-wide view of the power-button voice conversation, so the agent runtime (same process)
 * can keep its large result card out of the way while the conversation speaks the result itself.
 */
internal object VoiceConversationState {
    private val mutableStage = MutableStateFlow(VoiceStage.IDLE)
    val stage: StateFlow<VoiceStage> = mutableStage.asStateFlow()

    @Volatile
    var active: Boolean = false
        private set

    fun begin() {
        active = true
        mutableStage.value = VoiceStage.LISTENING
    }

    fun update(stage: VoiceStage) {
        if (active) mutableStage.value = stage
    }

    fun end() {
        active = false
        mutableStage.value = VoiceStage.IDLE
    }
}

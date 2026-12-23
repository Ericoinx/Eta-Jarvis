package io.github.mangi.eta.agent.overlay

import android.graphics.Rect
import java.util.concurrent.CopyOnWriteArraySet

/**
 * Where the agent is about to act on the physical screen, in real screen pixels. Published right
 * before the gesture is injected; listeners (the floating cursor) only animate and never delay it.
 */
internal sealed interface AgentCursorEvent {
    data class Tap(val x: Int, val y: Int) : AgentCursorEvent
    data class LongPress(val x: Int, val y: Int, val durationMs: Int) : AgentCursorEvent
    data class Swipe(val x1: Int, val y1: Int, val x2: Int, val y2: Int, val durationMs: Int, val scroll: Boolean) : AgentCursorEvent
    /** Text entry; [bounds] is the target field when known, otherwise the focused input is used. */
    data class Type(val bounds: Rect?) : AgentCursorEvent
}

internal object AgentCursorEvents {
    private val listeners = CopyOnWriteArraySet<(AgentCursorEvent) -> Unit>()

    fun addListener(listener: (AgentCursorEvent) -> Unit) { listeners += listener }
    fun removeListener(listener: (AgentCursorEvent) -> Unit) { listeners -= listener }

    fun publish(event: AgentCursorEvent) {
        listeners.forEach { listener -> runCatching { listener(event) } }
    }
}

package io.github.mangi.eta.agent.voice.cursor

import android.content.Context
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RectF
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.GestureDetector
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityNodeInfo
import io.github.mangi.eta.agent.accessibility.AgentAccessibilityService
import io.github.mangi.eta.agent.overlay.AgentCursorEvent
import io.github.mangi.eta.agent.overlay.AgentCursorEvents
import io.github.mangi.eta.agent.overlay.AgentOverlayClearance
import io.github.mangi.eta.agent.screen.ScreenFrameHub
import io.github.mangi.eta.agent.voice.conversation.VoiceStage
import io.github.mangi.eta.core.AndroidAgentLogger
import kotlin.math.roundToInt

/**
 * Eta's floating cursor for the voice conversation.
 *
 * Two windows: a full-screen visual layer that never takes touches (FLAG_NOT_TOUCHABLE), and a
 * small invisible handle over the parked cursor that takes a tap (stop) or a long press (text
 * panel). The handle yields to agent gestures through [AgentOverlayClearance], and the visual layer
 * is hidden from processed screen frames through [ScreenFrameHub.CaptureShield]. With Eta's
 * accessibility service both are TYPE_ACCESSIBILITY_OVERLAY windows, which Eta's screenshot policy
 * already excludes from what the model sees.
 */
internal class EtaFloatingCursor(
    private val context: Context,
    private val onTap: () -> Unit,
    private val onLongPress: () -> Unit,
) : ScreenFrameHub.CaptureShield, AgentOverlayClearance.Host {
    private val main = Handler(Looper.getMainLooper())
    private var windowManager: WindowManager? = null
    private var layer: EtaCursorView? = null
    private var handle: View? = null
    private var handleParams: WindowManager.LayoutParams? = null
    private var handleYielded = false
    private val restoreHandle = Runnable { setHandleTouchable(true) }
    private val cursorListener: (AgentCursorEvent) -> Unit = { event -> main.post { onAgentEvent(event) } }

    val shown: Boolean get() = layer?.isAttachedToWindow == true

    override val visibleOnScreen: Boolean get() = shown && layer?.hiddenForCapture == false

    fun show(): Boolean {
        if (layer != null) return true
        val service = AgentAccessibilityService.current()
        val host: Context = service ?: context
        val type = if (service != null) {
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY
        } else {
            if (!Settings.canDrawOverlays(context)) return false
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        }
        val wm = host.getSystemService(WindowManager::class.java) ?: return false
        val view = EtaCursorView(host)
        val layerParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            type,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            setFitInsetsTypes(0)
            layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            windowAnimations = 0
            title = "EtaVoiceCursor"
            // Untrusted (non-accessibility) overlays must stay at or below the system's obscuring
            // opacity, otherwise Android blocks touches that pass through them.
            if (type == WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY) alpha = UNTRUSTED_MAX_ALPHA
        }
        val added = runCatching { wm.addView(view, layerParams) }.onFailure {
            AndroidAgentLogger.warn("Eta voice cursor addView failed: type=${it.javaClass.simpleName}")
        }.isSuccess
        if (!added) return false
        windowManager = wm
        layer = view
        view.onParkChanged = { updateHandlePosition() }
        addHandle(wm, host, type)
        AgentCursorEvents.addListener(cursorListener)
        ScreenFrameHub.addShield(this)
        AgentOverlayClearance.attachExtra(this)
        return true
    }

    private fun addHandle(wm: WindowManager, host: Context, type: Int) {
        val size = (HANDLE_DP * host.resources.displayMetrics.density).roundToInt()
        val detector = GestureDetector(host, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent): Boolean = true
            override fun onSingleTapUp(e: MotionEvent): Boolean {
                onTap()
                return true
            }
            override fun onLongPress(e: MotionEvent) {
                onLongPress()
            }
        })
        val view = object : View(host) {
            @Suppress("ClickableViewAccessibility")
            override fun onTouchEvent(event: MotionEvent): Boolean = detector.onTouchEvent(event)
        }.apply {
            contentDescription = "Eta voice cursor: tap to stop, long press for the text panel"
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
        }
        val params = WindowManager.LayoutParams(
            size, size, type,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            setFitInsetsTypes(0)
            layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            windowAnimations = 0
            title = "EtaVoiceCursorHandle"
            x = -size
            y = -size
        }
        runCatching { wm.addView(view, params) }.onSuccess {
            handle = view
            handleParams = params
            updateHandlePosition()
        }.onFailure {
            AndroidAgentLogger.warn("Eta voice cursor handle addView failed: type=${it.javaClass.simpleName}")
        }
    }

    private fun updateHandlePosition() {
        val view = handle ?: return
        val params = handleParams ?: return
        val cursor = layer ?: return
        val (px, py) = cursor.parkPoint()
        if (px < 0) return
        val density = view.resources.displayMetrics.density
        val centre = 12.5f * density
        params.x = (px + centre - params.width / 2f).roundToInt()
        params.y = (py + centre - params.height / 2f).roundToInt()
        runCatching { windowManager?.updateViewLayout(view, params) }
    }

    fun setStage(stage: VoiceStage) { layer?.stage = stage }
    fun setLevel(level: Float) { layer?.level = level }
    fun caption(text: String?, durationMs: Long = 4_500L) { layer?.showCaption(text, durationMs) }

    private fun onAgentEvent(event: AgentCursorEvent) {
        val view = layer ?: return
        when (event) {
            is AgentCursorEvent.Tap -> view.moveTo(event.x.toFloat(), event.y.toFloat(), press = true)
            is AgentCursorEvent.LongPress ->
                view.moveTo(event.x.toFloat(), event.y.toFloat(), press = true, longPressMs = event.durationMs)
            is AgentCursorEvent.Swipe -> view.swipe(
                event.x1.toFloat(), event.y1.toFloat(), event.x2.toFloat(), event.y2.toFloat(), event.durationMs,
            )
            is AgentCursorEvent.Type -> {
                val bounds = event.bounds ?: focusedInputBounds()
                if (bounds != null) view.typing(RectF(bounds))
            }
        }
    }

    private fun focusedInputBounds(): Rect? {
        val service = AgentAccessibilityService.current() ?: return null
        return runCatching {
            val node = service.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: return null
            Rect().also(node::getBoundsInScreen).takeIf { !it.isEmpty }
        }.getOrNull()
    }

    override fun hideForCapture() { layer?.hiddenForCapture = true }
    override fun restoreAfterCapture() { layer?.hiddenForCapture = false }

    // AgentOverlayClearance.Host: the handle steps aside when an agent gesture lands on it.
    override fun capsuleTouchBounds(): Rect? {
        val params = handleParams ?: return null
        if (handle?.isAttachedToWindow != true || handleYielded) return null
        return Rect(params.x, params.y, params.x + params.width, params.y + params.height)
    }

    override fun yieldCapsule() = setHandleTouchable(false)

    override fun scheduleCapsuleRestore(delayMs: Long) {
        main.removeCallbacks(restoreHandle)
        main.postDelayed(restoreHandle, delayMs)
    }

    override fun cancelRestore() = main.removeCallbacks(restoreHandle)

    private fun setHandleTouchable(touchable: Boolean) {
        val view = handle ?: return
        val params = handleParams ?: return
        handleYielded = !touchable
        params.flags = if (touchable) {
            params.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
        } else {
            params.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        }
        runCatching { windowManager?.updateViewLayout(view, params) }
    }

    fun hide() {
        AgentCursorEvents.removeListener(cursorListener)
        ScreenFrameHub.removeShield(this)
        AgentOverlayClearance.detachExtra(this)
        main.removeCallbacks(restoreHandle)
        val wm = windowManager
        listOfNotNull(handle, layer).forEach { view -> runCatching { wm?.removeView(view) } }
        handle = null
        handleParams = null
        layer = null
        windowManager = null
        handleYielded = false
    }

    private companion object {
        const val HANDLE_DP = 56
        const val UNTRUSTED_MAX_ALPHA = 0.8f
    }
}

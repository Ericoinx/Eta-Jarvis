package io.github.mangi.eta.agent.voice.cursor

// The cursor image (res/drawable-nodpi/eta_cursor_joy.png) and its look and motion (shadow,
// glide, press pulse and squash, edge flip, rocking idle, parking spot, speech bubble and voice
// bars) come from Joyride (https://github.com/Ericoinx/joyride, SkydivePointer.kt, CursorIdle.kt,
// SkydiveBubble.kt, SkydiveAnnouncement.kt, VoiceBars.kt), used under the MIT License:
// Copyright (c) 2026 Thomas Dimson and contributors. See NOTICE at the repository root.

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BlurMaskFilter
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.os.SystemClock
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.text.TextUtils
import android.util.TypedValue
import android.view.View
import io.github.mangi.eta.R
import io.github.mangi.eta.agent.voice.conversation.VoiceStage
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Full-screen, non-touchable canvas for Eta's floating cursor: Joyride's "Joy" pointer, whose tip
 * is the exact point the agent acts on. It glides to taps, swipes and text fields, pulses and
 * squashes on presses, rocks gently around its tip at rest, and shows the conversation state
 * (listening and speaking voice bars, thinking dots) and captions in a speech bubble beside it.
 */
@SuppressLint("ViewConstructor")
internal class EtaCursorView(context: Context) : View(context) {
    private val d = resources.displayMetrics.density

    var stage: VoiceStage = VoiceStage.LISTENING
        set(value) { field = value; kick() }
    var level: Float = 0f
    var hiddenForCapture = false
        set(value) { field = value; invalidate() }

    // The rounded tip of the rendered cursor is at (4, 4) inside its 44 dp box.
    private val box = 44f * d
    private val tip = 4f * d
    private val ink = 0xff161522.toInt()

    private val sprite: Bitmap
    private val spriteShadow: Bitmap
    private val shadowOffset = IntArray(2)
    private val spritePaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val shadowPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply {
        color = 0xbd10142c.toInt()
    }

    private var parkX = -1f
    private var parkY = -1f
    private var curX = -1f
    private var curY = -1f
    private var fromX = 0f
    private var fromY = 0f
    private var toX = 0f
    private var toY = 0f
    private var glideStart = 0L
    private var glideMs = 0L
    private var flipX = 1f
    private var flipY = 1f
    private var pressAt = -1L
    private var lastActionAt = 0L
    private var returnHomeAfterMs = RETURN_HOME_MS
    private val idle = CursorIdle()
    private val idleEpoch = now()

    private data class Pulse(val x: Float, val y: Float, val start: Long, val holdMs: Int)
    private val pulses = ArrayList<Pulse>()
    private var trail: FloatArray? = null
    private var trailStart = 0L
    private var trailMs = 0L
    private var caret: RectF? = null
    private var caretUntil = 0L

    private var caption: String? = null
    private var captionLayout: StaticLayout? = null
    private var captionLayoutWidth = 0
    private var captionStart = 0L
    private var captionMs = 0L

    private val bars = VoiceBars()
    private val bands = DoubleArray(VoiceBars.BANDS)

    private val pen = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    // SkydiveBubble: near-black fill, soft drop shadow, one-pixel light outline.
    private val bubbleFill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xf5111111.toInt()
        setShadowLayer(8f * d, 0f, 4f * d, 0x40000000)
    }
    private val bubbleOutline = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1f
        color = 0x26ffffff
    }
    private val bubbleText = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, TEXT_SP, resources.displayMetrics)
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    }
    private val tmp = RectF()

    init {
        // Exposed (not focusable) so the accessibility window resolves to Eta's package and
        // Eta's screenshot policy keeps this overlay out of every frame sent to the model.
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES
        contentDescription = "Eta cursor"
        isFocusable = false
        isClickable = false
        val size = box.roundToInt().coerceAtLeast(1)
        val raw = BitmapFactory.decodeResource(resources, R.drawable.eta_cursor_joy)
        sprite = Bitmap.createScaledBitmap(raw, size, size, true).also { if (it !== raw) raw.recycle() }
        // Joyride draws the image on a software layer with setShadowLayer(2.5dp, 0, 1dp); bake the
        // same blurred silhouette once so the full-screen layer stays hardware accelerated.
        spriteShadow = sprite.extractAlpha(
            Paint().apply { maskFilter = BlurMaskFilter(2.5f * d, BlurMaskFilter.Blur.NORMAL) },
            shadowOffset,
        )
    }

    /** Tip position of the parked cursor, in screen pixels. */
    fun parkPoint(): Pair<Float, Float> = parkX to parkY

    /** Offset from the tip to the middle of Joy's body, where the touch handle sits. */
    fun bodyOffset(): Float = 16f * d

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        // Park Joy just left of center, with the eyes one-third down the screen.
        parkX = w * .38f - box / 2f + tip
        parkY = h / 3f - 17f * d + tip
        if (curX < 0 || oldw != w || oldh != h) {
            curX = parkX; curY = parkY; toX = parkX; toY = parkY; glideMs = 0
            flipX = CursorMotion.flip(parkX, w.toFloat(), EDGE_REACH_DP * d)
            flipY = CursorMotion.flip(parkY, h.toFloat(), EDGE_REACH_DP * d)
        }
        onParkChanged?.invoke()
    }

    var onParkChanged: (() -> Unit)? = null
    val atPark: Boolean get() = glideMs == 0L && curX == parkX && curY == parkY

    fun moveTo(x: Float, y: Float, press: Boolean = false, longPressMs: Int = 0) {
        val t = now()
        startGlide(x, y, t, CursorMotion.TRAVEL_MS, press)
        lastActionAt = t
        returnHomeAfterMs = RETURN_HOME_MS + longPressMs
        if (press) {
            pulses += Pulse(x, y, t, longPressMs)
            pressAt = t
        }
        kick()
    }

    fun swipe(x1: Float, y1: Float, x2: Float, y2: Float, durationMs: Int) {
        val t = now()
        // Touch down at the start (with Joyride's press), then ride the drag for its real duration.
        startGlide(x1, y1, t, CursorMotion.TRAVEL_MS, press = true)
        pulses += Pulse(x1, y1, t, 0)
        pressAt = t
        trail = floatArrayOf(x1, y1, x2, y2)
        trailStart = t + glideMs
        trailMs = durationMs.toLong().coerceAtLeast(CursorMotion.DRAG_TRAVEL_MS)
        idle.move(rockClock(t), glideMs + trailMs)
        flipX = CursorMotion.flip(x2, width.toFloat(), EDGE_REACH_DP * d)
        flipY = CursorMotion.flip(y2, height.toFloat(), EDGE_REACH_DP * d)
        lastActionAt = t
        returnHomeAfterMs = RETURN_HOME_MS + glideMs + trailMs
        kick()
    }

    fun typing(bounds: RectF) {
        val x = bounds.left + min(bounds.width() * 0.12f, 28f * d)
        val y = bounds.centerY()
        moveTo(x, y, press = false)
        caret = RectF(bounds)
        caretUntil = now() + 1_600L
        returnHomeAfterMs = RETURN_HOME_MS + 1_600L
    }

    fun showCaption(text: String?, durationMs: Long = 4_500L) {
        val clean = text?.trim()?.replace(Regex("\\s+"), " ")?.take(MAX_CAPTION_CHARS)
        if (clean.isNullOrEmpty()) {
            caption = null; captionLayout = null
        } else {
            caption = clean
            captionLayout = null
            captionStart = now()
            captionMs = durationMs
        }
        kick()
    }

    fun goHome() {
        if (parkX < 0) return
        val t = now()
        startGlide(parkX, parkY, t, CursorMotion.glideMs(CursorMotion.distance(curX, curY, parkX, parkY), d), false)
        kick()
    }

    private fun startGlide(x: Float, y: Float, t: Long, durationMs: Long, press: Boolean) {
        if (curX < 0) { curX = x; curY = y }
        val moved = x != toX || y != toY || glideMs > 0
        fromX = curX; fromY = curY; toX = x; toY = y
        glideStart = t
        glideMs = if (curX == x && curY == y) 0L else durationMs
        if (glideMs == 0L) { curX = x; curY = y }
        if (moved || press) idle.move(rockClock(t), if (press) max(durationMs, CursorMotion.PRESS_MS) else durationMs)
        flipX = CursorMotion.flip(x, width.toFloat(), EDGE_REACH_DP * d)
        flipY = CursorMotion.flip(y, height.toFloat(), EDGE_REACH_DP * d)
    }

    private fun kick() { postInvalidateOnAnimation() }

    override fun onDraw(canvas: Canvas) {
        val t = now()
        advance(t)
        if (!hiddenForCapture) {
            drawPulses(canvas, t)
            drawTrail(canvas, t)
            drawCaret(canvas, t)
            drawBubble(canvas, t)
            drawCursor(canvas, t)
        }
        // Keep animating while visible: the idle rocking and the state bubble are continuous.
        if (isShown) postInvalidateOnAnimation()
    }

    private fun advance(t: Long) {
        if (glideMs > 0) {
            val p = ((t - glideStart).toFloat() / glideMs).coerceIn(0f, 1f)
            val e = CursorMotion.glide(p)
            curX = CursorMotion.lerp(fromX, toX, e)
            curY = CursorMotion.lerp(fromY, toY, e)
            if (p >= 1f) { curX = toX; curY = toY; glideMs = 0 }
        }
        val path = trail
        if (path != null && glideMs == 0L && t >= trailStart) {
            val p = ((t - trailStart).toFloat() / trailMs).coerceIn(0f, 1f)
            curX = CursorMotion.lerp(path[0], path[2], p)
            curY = CursorMotion.lerp(path[1], path[3], p)
            toX = curX; toY = curY
            if (p >= 1f && t - trailStart > trailMs + TRAIL_FADE_MS) trail = null
        }
        if (lastActionAt > 0 && t - lastActionAt > returnHomeAfterMs && trail == null && glideMs == 0L &&
            (curX != parkX || curY != parkY)) {
            lastActionAt = 0
            goHome()
        }
        pulses.removeAll { t - it.start > CursorMotion.PULSE_MS + it.holdMs }
        if (pressAt >= 0 && t - pressAt > CursorMotion.PRESS_MS) pressAt = -1
        if (caret != null && t > caretUntil) caret = null
        if (caption != null && t - captionStart > captionMs + CAPTION_FADE_MS) { caption = null; captionLayout = null }
        when (stage) {
            VoiceStage.LISTENING -> CursorMotion.bands(level, t, bands)
            VoiceStage.SPEAKING -> CursorMotion.speakingBands(t, bands)
            else -> bands.fill(0.0)
        }
        bars.level(bands, t)
        bars.advance(t)
    }

    private fun rockClock(t: Long) = t - idleEpoch

    private fun drawCursor(canvas: Canvas, t: Long) {
        if (curX < 0) return
        var sx = flipX
        var sy = flipY
        if (pressAt >= 0) {
            // Squash on the press, then overshoot back (Joyride: .82 x .74 over 190 ms).
            val e = CursorMotion.overshoot((t - pressAt).toFloat() / CursorMotion.PRESS_MS)
            sx *= CursorMotion.lerp(.82f, 1f, e)
            sy *= CursorMotion.lerp(.74f, 1f, e)
        }
        val dim = if (stage == VoiceStage.PAUSED || stage == VoiceStage.IDLE) 0.55f else 1f
        canvas.save()
        canvas.translate(curX, curY)
        canvas.rotate(idle.angle(rockClock(t)))
        canvas.scale(sx, sy)
        shadowPaint.alpha = (0xbd * dim).toInt()
        canvas.drawBitmap(spriteShadow, -tip + shadowOffset[0], -tip + shadowOffset[1] + 1f * d, shadowPaint)
        spritePaint.alpha = (255 * dim).toInt()
        canvas.drawBitmap(sprite, -tip, -tip, spritePaint)
        canvas.restore()
    }

    private fun drawRing(canvas: Canvas, x: Float, y: Float, radius: Float, alpha: Float, sweep: Float = 360f) {
        // Joyride's pulse: a dark 5 dp ring under a white 3 dp ring.
        tmp.set(x - radius, y - radius, x + radius, y + radius)
        pen.color = withAlpha(ink, alpha)
        pen.strokeWidth = 5f * d
        canvas.drawArc(tmp, -90f, sweep, false, pen)
        pen.color = withAlpha(Color.WHITE, alpha)
        pen.strokeWidth = 3f * d
        canvas.drawArc(tmp, -90f, sweep, false, pen)
    }

    private fun drawPulses(canvas: Canvas, t: Long) {
        for (p in pulses) {
            val age = t - p.start
            if (p.holdMs > 0 && age < p.holdMs) {
                // Long press: the same ring fills while the press is held.
                drawRing(canvas, p.x, p.y, 27f * d, 0.9f, 360f * age / p.holdMs)
                if (age < CursorMotion.PULSE_MS) drawPulse(canvas, p.x, p.y, age)
                continue
            }
            drawPulse(canvas, p.x, p.y, if (p.holdMs > 0) age - p.holdMs else age)
        }
    }

    private fun drawPulse(canvas: Canvas, x: Float, y: Float, age: Long) {
        val e = CursorMotion.accelerateDecelerate(age.toFloat() / CursorMotion.PULSE_MS)
        val scale = CursorMotion.lerp(.25f, 1f, e)
        canvas.save()
        canvas.scale(scale, scale, x, y)
        drawRing(canvas, x, y, 27f * d, 1f - e)
        canvas.restore()
    }

    private fun drawTrail(canvas: Canvas, t: Long) {
        val path = trail ?: return
        if (t < trailStart) return
        val p = ((t - trailStart).toFloat() / trailMs).coerceIn(0f, 1f)
        val fade = if (t - trailStart > trailMs) 1f - ((t - trailStart - trailMs).toFloat() / TRAIL_FADE_MS).coerceIn(0f, 1f) else 1f
        val ex = CursorMotion.lerp(path[0], path[2], p)
        val ey = CursorMotion.lerp(path[1], path[3], p)
        pen.strokeCap = Paint.Cap.ROUND
        pen.color = withAlpha(ink, 0.55f * fade)
        pen.strokeWidth = 5f * d
        canvas.drawLine(path[0], path[1], ex, ey, pen)
        pen.color = withAlpha(Color.WHITE, 0.9f * fade)
        pen.strokeWidth = 3f * d
        canvas.drawLine(path[0], path[1], ex, ey, pen)
        pen.strokeCap = Paint.Cap.BUTT
    }

    private fun drawCaret(canvas: Canvas, t: Long) {
        val field = caret ?: return
        tmp.set(field)
        tmp.inset(-3f * d, -3f * d)
        pen.pathEffect = DashPathEffect(floatArrayOf(6f * d, 4f * d), ((t / 25) % 100).toFloat())
        pen.color = withAlpha(ink, 0.6f)
        pen.strokeWidth = 4f * d
        canvas.drawRoundRect(tmp, 10f * d, 10f * d, pen)
        pen.color = Color.WHITE
        pen.strokeWidth = 2f * d
        canvas.drawRoundRect(tmp, 10f * d, 10f * d, pen)
        pen.pathEffect = null
        if ((t / 450) % 2 == 0L) {
            val x = field.left + min(field.width() * 0.12f, 28f * d) + 14f * d
            fill.color = ink
            tmp.set(x - 1f * d, field.centerY() - 10f * d, x + 3f * d, field.centerY() + 10f * d)
            canvas.drawRoundRect(tmp, d, d, fill)
            fill.color = Color.WHITE
            tmp.set(x, field.centerY() - 9f * d, x + 2f * d, field.centerY() + 9f * d)
            canvas.drawRect(tmp, fill)
        }
    }

    private enum class Indicator { NONE, BARS, DOTS }

    private fun indicator(): Indicator = when (stage) {
        VoiceStage.LISTENING, VoiceStage.SPEAKING -> Indicator.BARS
        VoiceStage.THINKING, VoiceStage.RECOGNIZING -> Indicator.DOTS
        else -> Indicator.NONE
    }

    private fun drawBubble(canvas: Canvas, t: Long) {
        if (curX < 0) return
        val kind = indicator()
        val text = caption
        if (kind == Indicator.NONE && text == null) return
        // SkydiveBubble keeps a 19:17 line height.
        val lineHeight = bubbleText.textSize * 19f / TEXT_SP
        val side = 12f * d
        val vertical = 8f * d
        val indicatorW = when (kind) {
            Indicator.BARS -> VoiceBars.BANDS * BAR_W_DP * d + (VoiceBars.BANDS - 1) * BAR_GAP_DP * d
            Indicator.DOTS -> 3 * DOT_GAP_DP * d - (DOT_GAP_DP - 2 * DOT_R_DP) * d
            Indicator.NONE -> 0f
        }
        val gap = if (kind != Indicator.NONE && text != null) 8f * d else 0f
        val maxText = (min(width * 0.62f, 280f * d) - indicatorW - gap - 2 * side).toInt().coerceAtLeast((60 * d).toInt())
        val layout = text?.let { value ->
            captionLayout?.takeIf { captionLayoutWidth == maxText } ?: StaticLayout.Builder
                .obtain(value, 0, value.length, bubbleText, maxText)
                .setAlignment(Layout.Alignment.ALIGN_NORMAL)
                .setMaxLines(4)
                .setEllipsize(TextUtils.TruncateAt.END)
                .build().also { captionLayout = it; captionLayoutWidth = maxText }
        }
        var textW = 0f
        if (layout != null) for (i in 0 until layout.lineCount) textW = max(textW, layout.getLineWidth(i))
        val contentH = max(lineHeight, layout?.height?.toFloat() ?: 0f)
        val w = side * 2 + indicatorW + gap + textW
        val h = vertical * 2 + contentH
        val alpha = if (text != null && kind == Indicator.NONE) {
            val age = t - captionStart
            if (age > captionMs) 1f - ((age - captionMs).toFloat() / CAPTION_FADE_MS).coerceIn(0f, 1f) else 1f
        } else 1f
        if (alpha <= 0f) return

        // Beside the cursor box, centred on Joy's eyes; on the other side when it does not fit, and
        // under (or over, near the bottom) the cursor when neither side has room, never covering it.
        val boxLeft = if (flipX > 0) curX - tip else curX - (box - tip)
        val boxRight = boxLeft + box
        val boxTop = if (flipY > 0) curY - tip else curY - (box - tip)
        val boxBottom = boxTop + box
        val margin = 8f * d
        val eyes = curY + flipY * 13f * d
        var left: Float
        var top: Float
        when {
            boxRight + margin + w <= width - margin -> { left = boxRight + margin; top = eyes - h / 2 }
            boxLeft - margin - w >= margin -> { left = boxLeft - margin - w; top = eyes - h / 2 }
            else -> {
                left = curX - w / 2
                top = if (boxBottom + 4f * d + h <= height - margin) boxBottom + 4f * d else boxTop - 4f * d - h
            }
        }
        left = left.coerceIn(margin, max(margin, width - w - margin))
        top = top.coerceIn(margin, max(margin, height - h - margin))
        tmp.set(left, top, left + w, top + h)
        val radius = if ((layout?.lineCount ?: 1) <= 1) h / 2 else min(24f * d, h / 3)
        bubbleFill.alpha = (0xf5 * alpha).toInt()
        canvas.drawRoundRect(tmp, radius, radius, bubbleFill)
        bubbleOutline.alpha = (0x26 * alpha).toInt()
        canvas.drawRoundRect(left - .5f, top - .5f, left + w + .5f, top + h + .5f, radius + .5f, radius + .5f, bubbleOutline)

        val midY = top + vertical + lineHeight / 2
        var x = left + side
        when (kind) {
            Indicator.BARS -> {
                val bw = BAR_W_DP * d
                for (i in 0 until VoiceBars.BANDS) {
                    val bh = (BAR_MIN_DP + (BAR_MAX_DP - BAR_MIN_DP) * bars.heights[i].coerceIn(0f, 1f)) * d
                    fill.color = withAlpha(Color.WHITE, alpha)
                    tmp.set(x, midY - bh / 2, x + bw, midY + bh / 2)
                    canvas.drawRoundRect(tmp, bw / 2, bw / 2, fill)
                    x += bw + BAR_GAP_DP * d
                }
                x -= BAR_GAP_DP * d
            }
            Indicator.DOTS -> {
                for (i in 0 until 3) {
                    fill.color = Color.WHITE
                    fill.alpha = (CursorMotion.dotOpacity(t, i) * alpha).toInt()
                    canvas.drawCircle(x + DOT_R_DP * d + i * DOT_GAP_DP * d, midY, DOT_R_DP * d, fill)
                }
                x += indicatorW
            }
            Indicator.NONE -> Unit
        }
        if (layout != null) {
            canvas.save()
            canvas.translate(x + gap, top + vertical + (contentH - layout.height) / 2)
            bubbleText.alpha = (255 * alpha).toInt()
            layout.draw(canvas)
            canvas.restore()
        }
    }

    private fun withAlpha(color: Int, a: Float): Int =
        (color and 0x00FFFFFF) or ((a.coerceIn(0f, 1f) * 255).toInt() shl 24)

    private fun now() = SystemClock.uptimeMillis()

    private companion object {
        const val RETURN_HOME_MS = 1_400L
        const val TRAIL_FADE_MS = 260L
        const val CAPTION_FADE_MS = 300L
        const val MAX_CAPTION_CHARS = 8_192
        const val TEXT_SP = 17f
        /** Joyride flips Joy when the tip is within 41 dp of the right or bottom edge. */
        const val EDGE_REACH_DP = 41f
        const val BAR_W_DP = 3f
        const val BAR_GAP_DP = 2.5f
        const val BAR_MIN_DP = 3f
        const val BAR_MAX_DP = 18f
        const val DOT_R_DP = 2.6f
        const val DOT_GAP_DP = 8f
    }
}

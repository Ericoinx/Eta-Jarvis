package io.github.mangi.eta.agent.voice.cursor

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.os.SystemClock
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.text.TextUtils
import android.view.View
import io.github.mangi.eta.agent.voice.conversation.VoiceStage
import kotlin.math.PI
import kotlin.math.acos
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Full-screen, non-touchable canvas for Eta's floating cursor: a small droplet pointer whose tip
 * is the exact point the agent acts on. It glides to taps, swipes and text fields, shows press
 * ripples, and animates the conversation state (listening halo, thinking orbit, speaking bars).
 */
@SuppressLint("ViewConstructor")
internal class EtaCursorView(context: Context) : View(context) {
    private val d = resources.displayMetrics.density

    var stage: VoiceStage = VoiceStage.LISTENING
        set(value) { field = value; stageChangedAt = now(); kick() }
    var level: Float = 0f
    var hiddenForCapture = false
        set(value) { field = value; invalidate() }

    private var stageChangedAt = now()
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
    private var lastActionAt = 0L
    private var returnHomeAfterMs = RETURN_HOME_MS

    private data class Ripple(val x: Float, val y: Float, val start: Long, val longPress: Boolean, val holdMs: Int)
    private val ripples = ArrayList<Ripple>()
    private var trail: FloatArray? = null
    private var trailStart = 0L
    private var trailMs = 0L
    private var caret: RectF? = null
    private var caretUntil = 0L

    private var caption: String? = null
    private var captionLayout: StaticLayout? = null
    private var captionStart = 0L
    private var captionMs = 0L

    private val body = Paint(Paint.ANTI_ALIAS_FLAG)
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2f * d
        color = Color.WHITE
        strokeJoin = Paint.Join.ROUND
    }
    private val shadow = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x33000000
        // Hardware-accelerated soft shadow (API 28+), so the full-screen layer stays on the GPU.
        setShadowLayer(4f * d, 0f, 1.5f * d, 0x66000000)
    }
    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val captionBg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xE61A1B26.toInt() }
    private val captionText = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 13f * d
    }
    private val droplet = Path()
    private val tmp = RectF()

    init {
        // Exposed (not focusable) so the accessibility window resolves to Eta's package and
        // Eta's screenshot policy keeps this overlay out of every frame sent to the model.
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES
        contentDescription = "Eta cursor"
        isFocusable = false
        isClickable = false
        buildDroplet()
    }

    /** Tip position of the parked cursor, in screen pixels. */
    fun parkPoint(): Pair<Float, Float> = parkX to parkY

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        parkX = w - 58f * d
        parkY = h * 0.6f
        if (curX < 0 || oldw != w || oldh != h) {
            curX = parkX; curY = parkY; toX = parkX; toY = parkY; glideMs = 0
        }
        onParkChanged?.invoke()
    }

    var onParkChanged: (() -> Unit)? = null
    val atPark: Boolean get() = glideMs == 0L && curX == parkX && curY == parkY

    private fun buildDroplet() {
        // Tip at (0,0); round body of radius R centred at (C,C); tangents join tip and body.
        val c = 12.5f * d
        val r = 9f * d
        val dist = sqrt(2f) * c
        val phi = Math.toDegrees(Math.atan2(-c.toDouble(), -c.toDouble())).toFloat()
        val alpha = Math.toDegrees(acos((r / dist).toDouble())).toFloat()
        droplet.reset()
        droplet.moveTo(0f, 0f)
        val a1 = Math.toRadians((phi + alpha).toDouble())
        droplet.lineTo(c + r * cos(a1).toFloat(), c + r * sin(a1).toFloat())
        tmp.set(c - r, c - r, c + r, c + r)
        droplet.arcTo(tmp, phi + alpha, 360f - 2 * alpha, false)
        droplet.close()
    }

    fun moveTo(x: Float, y: Float, press: Boolean = false, longPressMs: Int = 0) {
        val t = now()
        startGlide(x, y, t)
        lastActionAt = t
        returnHomeAfterMs = RETURN_HOME_MS + longPressMs
        if (press) ripples += Ripple(x, y, t + glideMs / 2, longPressMs > 0, longPressMs)
        kick()
    }

    fun swipe(x1: Float, y1: Float, x2: Float, y2: Float, durationMs: Int) {
        val t = now()
        startGlide(x1, y1, t)
        // After reaching the start, ride the swipe path for its real duration.
        trail = floatArrayOf(x1, y1, x2, y2)
        trailStart = t + glideMs
        trailMs = durationMs.toLong().coerceAtLeast(120L)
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
        val clean = text?.trim()?.replace(Regex("\\s+"), " ")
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
        startGlide(parkX, parkY, now())
        kick()
    }

    private fun startGlide(x: Float, y: Float, t: Long) {
        if (curX < 0) { curX = x; curY = y }
        fromX = curX; fromY = curY; toX = x; toY = y
        glideStart = t
        glideMs = CursorMotion.glideMs(CursorMotion.distance(fromX, fromY, toX, toY), d)
    }

    private fun kick() { postInvalidateOnAnimation() }

    override fun onDraw(canvas: Canvas) {
        val t = now()
        advance(t)
        if (!hiddenForCapture) {
            drawRipples(canvas, t)
            drawTrail(canvas, t)
            drawCaret(canvas, t)
            drawCursor(canvas, t)
            drawCaption(canvas, t)
        }
        // Keep animating while visible: idle sway, halo and state motion are continuous.
        if (isShown) postInvalidateOnAnimation()
    }

    private fun advance(t: Long) {
        if (glideMs > 0) {
            val p = ((t - glideStart).toFloat() / glideMs).coerceIn(0f, 1f)
            val e = CursorMotion.easeOut(p)
            curX = CursorMotion.lerp(fromX, toX, e)
            curY = CursorMotion.lerp(fromY, toY, e)
            if (p >= 1f) { curX = toX; curY = toY; glideMs = 0 }
        }
        val path = trail
        if (path != null && glideMs == 0L && t >= trailStart) {
            val p = ((t - trailStart).toFloat() / trailMs).coerceIn(0f, 1f)
            curX = CursorMotion.lerp(path[0], path[2], p)
            curY = CursorMotion.lerp(path[1], path[3], p)
            if (p >= 1f && t - trailStart > trailMs + TRAIL_FADE_MS) trail = null
        }
        if (lastActionAt > 0 && t - lastActionAt > returnHomeAfterMs && trail == null && glideMs == 0L &&
            (curX != parkX || curY != parkY)) {
            lastActionAt = 0
            goHome()
        }
        ripples.removeAll { t - it.start > RIPPLE_MS + it.holdMs }
        if (caret != null && t > caretUntil) caret = null
        if (caption != null && t - captionStart > captionMs + CAPTION_FADE_MS) { caption = null; captionLayout = null }
    }

    private fun stageColors(): Pair<Int, Int> = when (stage) {
        VoiceStage.LISTENING -> 0xFF3FA9FF.toInt() to 0xFF6C63FF.toInt()
        VoiceStage.RECOGNIZING -> 0xFF35C6E0.toInt() to 0xFF4F7BFF.toInt()
        VoiceStage.THINKING -> 0xFF7A5CFF.toInt() to 0xFFC05CFF.toInt()
        VoiceStage.SPEAKING -> 0xFF22C3A6.toInt() to 0xFF3F8CFF.toInt()
        VoiceStage.ERROR -> 0xFFFF8A3D.toInt() to 0xFFE5484D.toInt()
        VoiceStage.PAUSED, VoiceStage.IDLE -> 0xFF8A90A6.toInt() to 0xFF5E6478.toInt()
    }

    private fun drawCursor(canvas: Canvas, t: Long) {
        if (curX < 0) return
        val gliding = glideMs > 0 || trail != null
        val sway = CursorMotion.swayDegrees(t, if (gliding) 0f else 1f)
        val (c1, c2) = stageColors()
        val cx = 12.5f * d
        val bodyR = 9f * d
        canvas.save()
        canvas.translate(curX, curY)
        canvas.rotate(sway)
        val dim = if (stage == VoiceStage.PAUSED) 0.55f else 1f

        // Listening halo reacts to the microphone level.
        if (stage == VoiceStage.LISTENING) {
            val s = CursorMotion.haloScale(level, t)
            ring.strokeWidth = 2f * d
            ring.color = withAlpha(c1, 0.55f * dim)
            canvas.drawCircle(cx, cx, bodyR * 1.75f * s, ring)
            ring.color = withAlpha(c1, 0.22f * dim)
            canvas.drawCircle(cx, cx, bodyR * 2.3f * s, ring)
        }
        if (stage == VoiceStage.RECOGNIZING) {
            ring.strokeWidth = 2.2f * d
            ring.color = withAlpha(c1, 0.75f)
            val sweep = ((t - stageChangedAt) % 900L) / 900f * 360f
            tmp.set(cx - bodyR * 1.7f, cx - bodyR * 1.7f, cx + bodyR * 1.7f, cx + bodyR * 1.7f)
            canvas.drawArc(tmp, sweep, 110f, false, ring)
        }

        canvas.drawPath(droplet, shadow)
        body.shader = LinearGradient(0f, 0f, cx + bodyR, cx + bodyR, c1, c2, Shader.TileMode.CLAMP)
        body.alpha = (255 * dim).toInt()
        canvas.drawPath(droplet, body)
        stroke.alpha = (255 * dim).toInt()
        canvas.drawPath(droplet, stroke)

        // State core inside the body.
        fill.color = Color.WHITE
        when (stage) {
            VoiceStage.LISTENING -> {
                val r = bodyR * (0.28f + 0.3f * level.coerceIn(0f, 1f))
                canvas.drawCircle(cx, cx, r, fill)
            }
            VoiceStage.THINKING -> {
                for (i in 0 until 3) {
                    val a = ((t - stageChangedAt) / 520.0 * 2 * PI + i * 2 * PI / 3).toFloat()
                    val orbit = bodyR * 1.55f
                    fill.color = withAlpha(if (i == 0) Color.WHITE else c2, 1f - i * 0.25f)
                    canvas.drawCircle(cx + orbit * cos(a), cx + orbit * sin(a), (2.4f - i * 0.4f) * d, fill)
                }
                fill.color = Color.WHITE
                canvas.drawCircle(cx, cx, bodyR * 0.22f, fill)
            }
            VoiceStage.SPEAKING -> {
                val w = 1.8f * d
                for (i in 0 until 3) {
                    val h = bodyR * (0.35f + 0.45f * ((sin((t / 140.0) + i * 1.3) + 1) / 2).toFloat())
                    val x = cx + (i - 1) * (w + 1.6f * d)
                    tmp.set(x - w / 2, cx - h / 2, x + w / 2, cx + h / 2)
                    canvas.drawRoundRect(tmp, w, w, fill)
                }
            }
            VoiceStage.RECOGNIZING -> canvas.drawCircle(cx, cx, bodyR * 0.25f, fill)
            VoiceStage.ERROR -> {
                tmp.set(cx - 1.2f * d, cx - 4.5f * d, cx + 1.2f * d, cx + 1.5f * d)
                canvas.drawRoundRect(tmp, d, d, fill)
                canvas.drawCircle(cx, cx + 3.6f * d, 1.3f * d, fill)
            }
            VoiceStage.PAUSED, VoiceStage.IDLE -> {
                tmp.set(cx - 3f * d, cx - 3.5f * d, cx - 1f * d, cx + 3.5f * d)
                canvas.drawRoundRect(tmp, d, d, fill)
                tmp.set(cx + 1f * d, cx - 3.5f * d, cx + 3f * d, cx + 3.5f * d)
                canvas.drawRoundRect(tmp, d, d, fill)
            }
        }
        canvas.restore()
    }

    private fun drawRipples(canvas: Canvas, t: Long) {
        val (c1, _) = stageColors()
        for (r in ripples) {
            if (t < r.start) continue
            val hold = r.holdMs.toLong()
            val p = ((t - r.start - hold).toFloat() / RIPPLE_MS).coerceIn(0f, 1f)
            if (r.longPress && t - r.start < hold) {
                // Long press: a ring that fills while held.
                val q = (t - r.start).toFloat() / hold
                ring.strokeWidth = 3f * d
                ring.color = withAlpha(c1, 0.85f)
                tmp.set(r.x - 22 * d, r.y - 22 * d, r.x + 22 * d, r.y + 22 * d)
                canvas.drawArc(tmp, -90f, 360f * q, false, ring)
                continue
            }
            ring.strokeWidth = (4f - 2.5f * p) * d
            ring.color = withAlpha(c1, 0.9f * (1f - p))
            canvas.drawCircle(r.x, r.y, (8f + 22f * p) * d, ring)
            fill.color = withAlpha(Color.WHITE, 0.5f * (1f - p))
            canvas.drawCircle(r.x, r.y, 5f * d * (1f - p), fill)
        }
    }

    private fun drawTrail(canvas: Canvas, t: Long) {
        val path = trail ?: return
        if (t < trailStart) return
        val p = ((t - trailStart).toFloat() / trailMs).coerceIn(0f, 1f)
        val fade = if (t - trailStart > trailMs) 1f - ((t - trailStart - trailMs).toFloat() / TRAIL_FADE_MS).coerceIn(0f, 1f) else 1f
        val (c1, c2) = stageColors()
        ring.strokeWidth = 5f * d
        ring.strokeCap = Paint.Cap.ROUND
        ring.shader = LinearGradient(path[0], path[1], path[2], path[3], withAlpha(c1, 0.05f * fade), withAlpha(c2, 0.75f * fade), Shader.TileMode.CLAMP)
        canvas.drawLine(path[0], path[1], CursorMotion.lerp(path[0], path[2], p), CursorMotion.lerp(path[1], path[3], p), ring)
        ring.shader = null
        ring.strokeCap = Paint.Cap.BUTT
    }

    private fun drawCaret(canvas: Canvas, t: Long) {
        val field = caret ?: return
        val (c1, _) = stageColors()
        ring.strokeWidth = 2f * d
        ring.color = withAlpha(c1, 0.8f)
        ring.pathEffect = android.graphics.DashPathEffect(floatArrayOf(6f * d, 4f * d), ((t / 25) % 100).toFloat())
        tmp.set(field)
        tmp.inset(-3f * d, -3f * d)
        canvas.drawRoundRect(tmp, 10f * d, 10f * d, ring)
        ring.pathEffect = null
        if ((t / 450) % 2 == 0L) {
            fill.color = c1
            val x = field.left + min(field.width() * 0.12f, 28f * d) + 14f * d
            tmp.set(x, field.centerY() - 9f * d, x + 2f * d, field.centerY() + 9f * d)
            canvas.drawRect(tmp, fill)
        }
    }

    private fun drawCaption(canvas: Canvas, t: Long) {
        val text = caption ?: return
        val maxWidth = (min(width * 0.62f, 260f * d)).toInt()
        val layout = captionLayout ?: StaticLayout.Builder.obtain(text, 0, text.length, captionText, maxWidth)
            .setAlignment(Layout.Alignment.ALIGN_NORMAL)
            .setMaxLines(3)
            .setEllipsize(TextUtils.TruncateAt.END)
            .build().also { captionLayout = it }
        val age = t - captionStart
        val alpha = when {
            age < 160 -> age / 160f
            age > captionMs -> 1f - ((age - captionMs).toFloat() / CAPTION_FADE_MS).coerceIn(0f, 1f)
            else -> 1f
        }
        var lw = 0f
        for (i in 0 until layout.lineCount) lw = max(lw, layout.getLineWidth(i))
        val padH = 10f * d
        val padV = 7f * d
        val w = lw + padH * 2
        val h = layout.height + padV * 2
        val bodyX = curX + 12.5f * d
        val onLeft = bodyX + 30f * d + w > width
        val left = if (onLeft) curX - 10f * d - w else bodyX + 22f * d
        val top = (curY + 12.5f * d - h / 2).coerceIn(8f * d, height - h - 8f * d)
        captionBg.alpha = (230 * alpha).toInt()
        tmp.set(left.coerceAtLeast(8f * d), top, left.coerceAtLeast(8f * d) + w, top + h)
        canvas.drawRoundRect(tmp, 14f * d, 14f * d, captionBg)
        canvas.save()
        canvas.translate(tmp.left + padH, tmp.top + padV)
        captionText.alpha = (255 * alpha).toInt()
        layout.draw(canvas)
        canvas.restore()
    }

    private fun withAlpha(color: Int, a: Float): Int =
        (color and 0x00FFFFFF) or ((a.coerceIn(0f, 1f) * 255).toInt() shl 24)

    private fun now() = SystemClock.uptimeMillis()

    private companion object {
        const val RETURN_HOME_MS = 1_400L
        const val RIPPLE_MS = 420L
        const val TRAIL_FADE_MS = 260L
        const val CAPTION_FADE_MS = 300L
    }
}

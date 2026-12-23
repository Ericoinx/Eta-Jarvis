package io.github.mangi.eta.agent.voice.cursor

// Motion curves, idle rocking and voice-bar springs ported from Joyride
// (https://github.com/Ericoinx/joyride, kernel/service/src/inc/fun/joyride/skydive/
// SkydivePointer.kt, CursorIdle.kt and VoiceBars.kt), used under the MIT License:
// Copyright (c) 2026 Thomas Dimson and contributors. See NOTICE at the repository root.

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.sin

/** Pure motion curves for the floating cursor (unit-tested; no Android types). */
internal object CursorMotion {
    /** Joyride's travel time for a pointer move that precedes an injected gesture. */
    const val TRAVEL_MS = 100L
    /** Joyride's travel time to the end of a drag. */
    const val DRAG_TRAVEL_MS = 200L
    const val PRESS_MS = 190L
    const val PULSE_MS = 310L

    /** Glide time back to the parked spot; short hops stay snappy, long trips stay readable. */
    fun glideMs(distancePx: Float, density: Float): Long {
        val dp = distancePx / density.coerceAtLeast(0.5f)
        return (150 + dp * 0.55f).toLong().coerceIn(150L, 420L)
    }

    /** Joyride's glide, PathInterpolator(.2, 0, .15, 1): a cubic bezier evaluated at time [t]. */
    fun glide(t: Float): Float = cubicBezier(t.coerceIn(0f, 1f), 0.2f, 0f, 0.15f, 1f)

    /** OvershootInterpolator with [tension] (Joyride's press squash uses 2). */
    fun overshoot(t: Float, tension: Float = 2f): Float {
        val x = t.coerceIn(0f, 1f) - 1f
        return x * x * ((tension + 1) * x + tension) + 1f
    }

    /** The default ViewPropertyAnimator curve (AccelerateDecelerateInterpolator). */
    fun accelerateDecelerate(t: Float): Float = (cos((t.coerceIn(0f, 1f) + 1) * PI) / 2 + 0.5).toFloat()

    fun lerp(a: Float, b: Float, t: Float): Float = a + (b - a) * t

    fun distance(x1: Float, y1: Float, x2: Float, y2: Float): Float = hypot(x2 - x1, y2 - y1)

    /** Joyride flips the cursor so it never leaves the screen: -1 near the right/bottom edge. */
    fun flip(tip: Float, extent: Float, reachPx: Float): Float = if (tip + reachPx > extent) -1f else 1f

    /** Opacity (0..255) of the i-th "thinking" dot; Joyride's connecting animation (1050 ms). */
    fun dotOpacity(nowMs: Long, index: Int): Int {
        val fraction = (nowMs % DOTS_PERIOD_MS).toDouble() / DOTS_PERIOD_MS
        return (166 + 89 * cos(2 * PI * (fraction - index * 0.18))).toInt().coerceIn(0, 255)
    }

    const val DOTS_PERIOD_MS = 1_050L

    /** Five speech bands from one 0..1 microphone level, gently varied so the bars feel alive. */
    fun bands(level: Float, nowMs: Long, out: DoubleArray) {
        val l = level.coerceIn(0f, 1f).toDouble()
        for (i in out.indices) {
            val shape = BAND_SHAPE[i % BAND_SHAPE.size]
            val wobble = 0.78 + 0.22 * sin(nowMs / 95.0 + i * 1.7)
            out[i] = if (l < 0.02) 0.0 else (l * shape * wobble).coerceIn(0.0, 1.0)
        }
    }

    /** Synthetic speaking bands (the TTS output has no level here). */
    fun speakingBands(nowMs: Long, out: DoubleArray) {
        for (i in out.indices) {
            val a = (sin(nowMs / 130.0 + i * 1.3) + 1) / 2
            val b = (sin(nowMs / 210.0 + i * 2.1) + 1) / 2
            out[i] = (0.2 + 0.7 * a * (0.5 + 0.5 * b)) * BAND_SHAPE[i % BAND_SHAPE.size]
        }
    }

    private val BAND_SHAPE = doubleArrayOf(0.55, 0.85, 1.0, 0.8, 0.5)

    private fun cubicBezier(x: Float, x1: Float, y1: Float, x2: Float, y2: Float): Float {
        if (x <= 0f) return 0f
        if (x >= 1f) return 1f
        // Solve bx(s) = x by bisection (monotonic for these control points), then return by(s).
        var lo = 0f
        var hi = 1f
        var s = x
        repeat(40) {
            s = (lo + hi) / 2
            if (bezier(s, x1, x2) < x) lo = s else hi = s
        }
        return bezier(s, y1, y2)
    }

    private fun bezier(s: Float, p1: Float, p2: Float): Float {
        val u = 1 - s
        return 3 * u * u * s * p1 + 3 * u * s * s * p2 + s * s * s
    }
}

/** Keep one continuous rocking phase through glides, presses and rapid changes of direction. */
internal class CursorIdle {
    companion object {
        const val PERIOD_MS = 4800L
        private const val FADE_OUT_MS = 150f
        private const val REST_MS = 240L
        private const val FADE_IN_MS = 480f
    }

    private var riseAt = 0L
    private var fallAt = 0L
    private var resumeAt = 0L

    fun reset() {
        resumeAt = 0L
    }

    fun move(now: Long, duration: Long) {
        // Further moves extend the pause without restarting the fade out.
        if (now >= resumeAt) {
            riseAt = resumeAt
            fallAt = now
        }
        resumeAt = maxOf(resumeAt, now + duration + REST_MS)
    }

    /** Rotation around the tip, in degrees. */
    fun angle(now: Long): Float {
        // If a move interrupts a fade in, continue that curve while easing it back to zero.
        val strength = if (now >= resumeAt) ease((now - resumeAt) / FADE_IN_MS)
            else ease((now - riseAt) / FADE_IN_MS) * (1f - ease((now - fallAt) / FADE_OUT_MS))
        val phase = (now % PERIOD_MS) * (2 * PI / PERIOD_MS)
        return (strength * (-3.5 * sin(phase) - .75 * sin(2 * phase))).toFloat()
    }

    private fun ease(progress: Float): Float {
        val x = progress.coerceIn(0f, 1f)
        return x * x * (3 - 2 * x)
    }
}

// Slightly longer than a 40 ms audio sample. Both rise and fall cover 90% in ~200 ms.
private const val SPRING_TIME_MS = 52f

/** Display-only springs for the five speech bands. All times use the UI animation clock. */
internal class VoiceBars {
    companion object { const val BANDS = 5 }

    val heights = FloatArray(BANDS)
    private val targets = FloatArray(heights.size)
    private val velocities = FloatArray(heights.size)
    private var lastUpdate = -1L

    /** Request a first frame only when a resting meter needs to move. */
    fun level(bands: DoubleArray, nowMs: Long): Boolean {
        // Audio arrives between frames. Follow the old targets up to this sample's time.
        advance(nowMs)
        var changed = false
        for (i in targets.indices) {
            val next = bands[i].toFloat()
            // Ignore tiny fluctuations, but always let silence bring a bar back to zero.
            if (abs(next - targets[i]) >= .04f || (next == 0f && targets[i] != 0f)) {
                targets[i] = next
                changed = true
            }
        }
        if (!changed || lastUpdate >= 0) return false
        lastUpdate = nowMs
        return true
    }

    /** Return whether another display frame is needed. */
    fun advance(nowMs: Long): Boolean {
        if (lastUpdate < 0) return false
        if (nowMs <= lastUpdate) return true
        // Exact critically damped spring, with velocity measured per spring time constant.
        val dt = (nowMs - lastUpdate) / SPRING_TIME_MS
        val decay = exp(-dt)
        var moving = false
        for (i in heights.indices) {
            val offset = heights[i] - targets[i]
            val step = (velocities[i] + offset) * dt
            val next = (offset + step) * decay
            val velocity = (velocities[i] - step) * decay
            if (abs(next) < .005f && abs(velocity) < .005f) {
                heights[i] = targets[i]
                velocities[i] = 0f
            } else {
                heights[i] = targets[i] + next
                velocities[i] = velocity
                moving = true
            }
        }
        lastUpdate = if (moving) nowMs else -1L
        return moving
    }

    fun reset() {
        heights.fill(0f); targets.fill(0f); velocities.fill(0f); lastUpdate = -1L
    }
}

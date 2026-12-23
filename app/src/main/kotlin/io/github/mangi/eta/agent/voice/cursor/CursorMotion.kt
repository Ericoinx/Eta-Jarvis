package io.github.mangi.eta.agent.voice.cursor

import kotlin.math.PI
import kotlin.math.hypot
import kotlin.math.pow
import kotlin.math.sin

/** Pure motion curves for the floating cursor (unit-tested; no Android types). */
internal object CursorMotion {
    const val SWAY_PERIOD_MS = 5_200L

    /** Gentle idle sway around the tip, in degrees. [strength] 0..1 fades it out while gliding. */
    fun swayDegrees(nowMs: Long, strength: Float): Float {
        val phase = (nowMs % SWAY_PERIOD_MS).toDouble() / SWAY_PERIOD_MS * 2 * PI
        return (strength * (2.6 * sin(phase) + 0.9 * sin(2 * phase + 0.7))).toFloat()
    }

    /** Glide time for a trip of [distancePx]; short hops stay snappy, long trips stay readable. */
    fun glideMs(distancePx: Float, density: Float): Long {
        val dp = distancePx / density.coerceAtLeast(0.5f)
        return (150 + dp * 0.55f).toLong().coerceIn(150L, 420L)
    }

    /** Ease-out quint for the glide; arrives soft without overshoot. */
    fun easeOut(t: Float): Float = 1f - (1f - t.coerceIn(0f, 1f)).pow(5)

    fun lerp(a: Float, b: Float, t: Float): Float = a + (b - a) * t

    fun distance(x1: Float, y1: Float, x2: Float, y2: Float): Float = hypot(x2 - x1, y2 - y1)

    /** Listening halo radius factor from a 0..1 microphone level with a soft floor and ceiling. */
    fun haloScale(level: Float, nowMs: Long): Float {
        val breathing = 0.06f * sin(nowMs / 420.0).toFloat()
        return 1f + breathing + 0.55f * level.coerceIn(0f, 1f).pow(0.7f)
    }
}

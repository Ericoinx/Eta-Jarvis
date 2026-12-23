package io.github.mangi.eta.agent.screen

import kotlin.math.abs

/**
 * Pure helpers for the live screen stream: a coarse luma signature per frame (for change and
 * stability detection without re-reading full frames) and a rolling frame-rate meter.
 */
internal object ScreenFrameMath {
    const val GRID_W = 24
    const val GRID_H = 48

    /** Average luma (0..255) over a [GRID_W] x [GRID_H] grid of a tightly packed RGBA buffer. */
    fun signature(rgba: ByteArray, width: Int, height: Int, rowBytes: Int = width * 4): IntArray {
        val out = IntArray(GRID_W * GRID_H)
        if (width <= 0 || height <= 0) return out
        for (gy in 0 until GRID_H) {
            val y0 = gy * height / GRID_H
            val y1 = maxOf(y0 + 1, (gy + 1) * height / GRID_H)
            for (gx in 0 until GRID_W) {
                val x0 = gx * width / GRID_W
                val x1 = maxOf(x0 + 1, (gx + 1) * width / GRID_W)
                // Sample a 4x4 lattice inside the cell; enough for change detection and cheap at 20 fps.
                var sum = 0
                var count = 0
                for (sy in 0 until 4) {
                    val y = (y0 + (y1 - y0) * sy / 4).coerceAtMost(height - 1)
                    val row = y * rowBytes
                    for (sx in 0 until 4) {
                        val x = (x0 + (x1 - x0) * sx / 4).coerceAtMost(width - 1)
                        val i = row + x * 4
                        val r = rgba[i].toInt() and 0xFF
                        val g = rgba[i + 1].toInt() and 0xFF
                        val b = rgba[i + 2].toInt() and 0xFF
                        sum += (r * 77 + g * 150 + b * 29) shr 8
                        count++
                    }
                }
                out[gy * GRID_W + gx] = sum / count
            }
        }
        return out
    }

    /** Fraction (0..1) of grid cells whose luma moved by more than [cellThreshold]. */
    fun difference(a: IntArray?, b: IntArray?, cellThreshold: Int = 10): Float {
        if (a == null || b == null || a.size != b.size || a.isEmpty()) return 1f
        var changed = 0
        for (i in a.indices) if (abs(a[i] - b[i]) > cellThreshold) changed++
        return changed.toFloat() / a.size
    }

    fun changed(a: IntArray?, b: IntArray?): Boolean = difference(a, b) >= CHANGE_FRACTION

    /** Two frames this close are treated as the same picture (cursor-free noise, blinking caret). */
    const val CHANGE_FRACTION = 0.004f

    /** Short edge of every live frame (Joyride's fixed pixel budget). */
    const val CAPTURE_SHORT_EDGE = 540

    /**
     * Joyride's capture size: 540 px on the short edge, the long edge even and in the screen's aspect,
     * the same pixel budget in both orientations (e.g. 1080x2408 -> 540x1204, 720x1280 -> 540x960).
     */
    fun captureSize(width: Int, height: Int): Pair<Int, Int> {
        require(width > 0 && height > 0)
        val half = CAPTURE_SHORT_EDGE / 2
        val longEdge = half * maxOf(width, height) / minOf(width, height) * 2
        return if (width > height) longEdge to CAPTURE_SHORT_EDGE else CAPTURE_SHORT_EDGE to longEdge
    }
}

/** Counts accepted frames over a sliding one-second window. */
internal class FrameRateMeter(private val windowNanos: Long = 1_000_000_000L) {
    private val stamps = ArrayDeque<Long>()

    @Synchronized
    fun mark(nowNanos: Long) {
        stamps.addLast(nowNanos)
        trim(nowNanos)
    }

    @Synchronized
    fun fps(nowNanos: Long): Float {
        trim(nowNanos)
        if (stamps.size < 2) return stamps.size.toFloat()
        val span = (stamps.last() - stamps.first()).coerceAtLeast(1L)
        return ((stamps.size - 1) * 1_000_000_000.0 / span).toFloat()
    }

    private fun trim(nowNanos: Long) {
        while (stamps.isNotEmpty() && nowNanos - stamps.first() > windowNanos) stamps.removeFirst()
    }
}

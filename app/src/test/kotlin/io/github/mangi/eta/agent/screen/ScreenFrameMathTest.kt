package io.github.mangi.eta.agent.screen

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ScreenFrameMathTest {
    private fun frame(w: Int, h: Int, paint: (x: Int, y: Int) -> Int): ByteArray {
        val out = ByteArray(w * h * 4)
        for (y in 0 until h) for (x in 0 until w) {
            val v = paint(x, y)
            val i = (y * w + x) * 4
            out[i] = v.toByte(); out[i + 1] = v.toByte(); out[i + 2] = v.toByte(); out[i + 3] = 0xFF.toByte()
        }
        return out
    }

    @Test
    fun identicalFramesAreUnchangedAndAMovedBlockIsAChange() {
        val w = 360; val h = 640
        val a = frame(w, h) { x, y -> if (x in 40..120 && y in 100..180) 240 else 20 }
        val b = frame(w, h) { x, y -> if (x in 40..120 && y in 100..180) 240 else 20 }
        val c = frame(w, h) { x, y -> if (x in 200..280 && y in 400..480) 240 else 20 }
        val sa = ScreenFrameMath.signature(a, w, h)
        assertEquals(0f, ScreenFrameMath.difference(sa, ScreenFrameMath.signature(b, w, h)))
        assertFalse(ScreenFrameMath.changed(sa, ScreenFrameMath.signature(b, w, h)))
        assertTrue(ScreenFrameMath.changed(sa, ScreenFrameMath.signature(c, w, h)))
    }

    @Test
    fun lowLevelNoiseIsNotAChange() {
        val w = 240; val h = 480
        val a = frame(w, h) { _, _ -> 100 }
        val b = frame(w, h) { x, y -> 100 + ((x * 31 + y * 17) % 5) - 2 }
        assertFalse(ScreenFrameMath.changed(ScreenFrameMath.signature(a, w, h), ScreenFrameMath.signature(b, w, h)))
    }

    @Test
    fun frameRateMeterReportsTwentyFps() {
        val meter = FrameRateMeter()
        var t = 0L
        repeat(40) { meter.mark(t); t += 50_000_000L }
        assertEquals(20f, meter.fps(t - 50_000_000L), 0.2f)
    }

    @Test
    fun captureSizeKeepsJoyridePixelBudget() {
        assertEquals(540 to 1204, ScreenFrameMath.captureSize(1080, 2408))
        assertEquals(540 to 960, ScreenFrameMath.captureSize(720, 1280))
        assertEquals(1204 to 540, ScreenFrameMath.captureSize(2408, 1080))
        val (w, h) = ScreenFrameMath.captureSize(1080, 2340)
        assertEquals(0, w % 2)
        assertEquals(0, h % 2)
    }
}

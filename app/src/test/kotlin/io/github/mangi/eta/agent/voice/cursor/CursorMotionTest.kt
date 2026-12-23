package io.github.mangi.eta.agent.voice.cursor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CursorMotionTest {
    @Test
    fun idleRockingIsSmallContinuousAndPausesWhileMoving() {
        val idle = CursorIdle()
        var previous = idle.angle(0)
        for (t in 16L..20_000L step 16L) {
            val angle = idle.angle(t)
            assertTrue(kotlin.math.abs(angle) <= 4.25f)
            assertTrue("jump at $t", kotlin.math.abs(angle - previous) < 0.2f)
            previous = angle
        }
        idle.move(20_000L, 100L)
        // Fully faded out shortly after the move starts, back after the rest.
        assertEquals(0f, idle.angle(20_200L), 0f)
        assertTrue(kotlin.math.abs(idle.angle(21_000L + CursorIdle.PERIOD_MS / 4)) > 1f)
    }

    @Test
    fun glidePressAndPulseCurvesEndExactly() {
        assertEquals(0f, CursorMotion.glide(0f), 0f)
        assertEquals(1f, CursorMotion.glide(1f), 0f)
        assertTrue(CursorMotion.glide(0.5f) > 0.5f)
        assertEquals(1f, CursorMotion.overshoot(1f), 1e-6f)
        assertTrue(CursorMotion.overshoot(0.6f) > 1f)
        assertEquals(1f, CursorMotion.accelerateDecelerate(1f), 1e-6f)
        assertEquals(150L, CursorMotion.glideMs(0f, 3f))
        assertEquals(420L, CursorMotion.glideMs(10_000f, 3f))
        assertEquals(-1f, CursorMotion.flip(1070f, 1080f, 123f), 0f)
        assertEquals(1f, CursorMotion.flip(100f, 1080f, 123f), 0f)
    }

    @Test
    fun voiceBarsFollowTheLevelAndRestInSilence() {
        val bars = VoiceBars()
        val bands = DoubleArray(VoiceBars.BANDS)
        CursorMotion.bands(1f, 0, bands)
        assertTrue(bars.level(bands, 0))
        for (t in 16L..600L step 16L) bars.advance(t)
        assertTrue(bars.heights.all { it > 0.3f })
        CursorMotion.bands(0f, 600, bands)
        bars.level(bands, 600)
        for (t in 616L..1_400L step 16L) bars.advance(t)
        assertTrue(bars.heights.all { it == 0f })
    }
}

package io.github.mangi.eta.agent.voice.cursor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CursorMotionTest {
    @Test
    fun swayIsSmallContinuousAndSilencedWhileGliding() {
        var previous = CursorMotion.swayDegrees(0, 1f)
        for (t in 16L..20_000L step 16L) {
            val angle = CursorMotion.swayDegrees(t, 1f)
            assertTrue(kotlin.math.abs(angle) <= 3.6f)
            assertTrue("jump at $t", kotlin.math.abs(angle - previous) < 0.2f)
            previous = angle
        }
        assertEquals(0f, CursorMotion.swayDegrees(1234, 0f), 0f)
    }

    @Test
    fun glideTimeIsBoundedAndEaseEndsExactly() {
        assertEquals(150L, CursorMotion.glideMs(0f, 3f))
        assertEquals(420L, CursorMotion.glideMs(10_000f, 3f))
        assertEquals(1f, CursorMotion.easeOut(1f), 0f)
        assertEquals(0f, CursorMotion.easeOut(0f), 0f)
        assertTrue(CursorMotion.haloScale(1f, 0) > CursorMotion.haloScale(0f, 0))
    }
}

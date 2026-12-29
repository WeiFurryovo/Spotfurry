package com.weifurry.spotfurry.presentation.components

import kotlin.math.abs
import kotlin.math.hypot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PlayerLayoutTest {
    @Test fun breakpointIsBasedOnAvailableDp() {
        val small = PlayerLayout(192f, 192f)
        assertFalse(small.large)
        assertEquals(64f, small.ring, 0f)
        assertEquals(54f, small.button, 0f)
        assertEquals(3f, small.stroke, 0f)
        assertEquals(26f, small.icon, 0f)
        assertFalse(PlayerLayout(224.9f, 227f).large)
        assertFalse(PlayerLayout(280f, 224f).large)
        for (d in listOf(225f, 454f / 2)) {
            val watch = PlayerLayout(d, d)
            assertTrue(watch.large)
            assertEquals(80f, watch.ring, 0f)
            assertEquals(62f, watch.button, 0f)
            assertEquals(70f, watch.progressButton, 0f)
            assertEquals(9f, watch.buttonPadding(false), 0f)
            assertEquals(5f, watch.buttonPadding(true), 0f)
            assertEquals(4f, watch.stroke, 0f)
            assertEquals(32f, watch.icon, 0f)
        }
    }

    @Test fun targetsAndPillsFitRoundDisplays() {
        for (d in 160..280) {
            val layout = PlayerLayout(d.toFloat(), d.toFloat())
            val radius = d / 2f
            val section = layout.section
            assertTrue(section >= 48f)
            assertEquals(d.toFloat(), section * 2 + layout.ring, .0001f)
            for (count in 2..(if (layout.threeActions) 3 else 2)) {
                val slot = layout.actionWidth / count
                assertTrue(slot >= 48f)
                for (index in 0 until count) {
                    val x = abs((index + .5f - count / 2f) * slot)
                    val y = layout.ring / 2 + section / 2 + layout.utilityOffset(count, index)
                    val endCap = layout.utilityHeight / 2
                    val outerEdge = hypot(x + layout.utilityWidth / 2 - endCap, y) + endCap
                    assertTrue("pill clipped at $d dp, slot $index", outerEdge <= radius)
                    assertTrue(y - endCap >= layout.ring / 2)
                }
            }
        }
    }

    @Test fun tallPhonePreviewDoesNotStretchControls() {
        val preview = PlayerLayout(393f, 864f)
        assertEquals(280f, preview.diameter, 0f)
        assertEquals(80f, preview.ring, 0f)
    }

    @Test fun unknownPositionDoesNotInventAProgressRing() {
        assertNull(playbackFraction(100L, -1L))
        assertNull(playbackFraction(100L, 0L))
        assertEquals(0f, playbackFraction(-20L, 24_000L)!!, 0f)
        assertEquals(.5f, playbackFraction(12_000L, 24_000L)!!, 0f)
        assertEquals(1f, playbackFraction(25_000L, 24_000L)!!, 0f)
    }
}

package com.weifurry.spotfurry.presentation.components

import org.junit.Assert.assertEquals
import org.junit.Test

class RotaryVolumeAccumulatorTest {

    @Test
    fun accumulatesSmoothDeltasUntilThreshold() {
        val acc = RotaryVolumeAccumulator(thresholdPx = 30f)
        assertEquals(0, acc.onDelta(10f))
        assertEquals(0, acc.onDelta(15f))
        assertEquals(1, acc.onDelta(10f)) // total 35 -> +1, residual 5
        assertEquals(0, acc.onDelta(20f)) // total 25 -> 0
        assertEquals(1, acc.onDelta(10f)) // total 35 -> +1
    }

    @Test
    fun reversesDirectionImmediatelyWithoutStaleCarryOver() {
        val acc = RotaryVolumeAccumulator(thresholdPx = 30f)
        assertEquals(0, acc.onDelta(25f))
        assertEquals(-1, acc.onDelta(-30f))
        assertEquals(0, acc.onDelta(-20f))
        assertEquals(1, acc.onDelta(30f))
    }

    @Test
    fun ignoresNonFiniteAndClampsSingleGiantFrame() {
        val acc = RotaryVolumeAccumulator(thresholdPx = 30f)
        assertEquals(0, acc.onDelta(Float.NaN))
        assertEquals(0, acc.onDelta(Float.POSITIVE_INFINITY))
        assertEquals(0, acc.onDelta(0f))
        assertEquals(1, acc.onDelta(500f))
        assertEquals(0, acc.onDelta(10f))
    }
}

package com.weifurry.spotfurry.presentation.components

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DeviceVolumeTest {
    @Test fun onlySingleStepsWithinTheReportedLimitsAreAllowed() {
        val silent = volumeLevel(0, 100)
        assertFalse(silent.canStep(-1))
        assertTrue(silent.canStep(1))
        val loud = volumeLevel(100, 100)
        assertFalse(loud.canStep(1))
        assertTrue(loud.canStep(-1))
        val middle = volumeLevel(50, 100)
        for (direction in listOf(-5, 0, 5)) assertFalse(middle.canStep(direction))
    }

    @Test fun fixedMissingOrInvalidLevelsAreReadOnly() {
        assertNull(volumeLevel(0, 0))
        assertNull(volumeLevel(1, 1, min = 1))
        assertNull(volumeLevel(1, 15, min = 2))
        assertNull(volumeLevel(-1, 100))
        assertNull(volumeLevel(101, 100))
        assertFalse(null.canStep(-1))
        assertFalse(null.canStep(1))
    }

    @Test fun watchUsesItsNativeStreamRangeWithoutPercentRounding() {
        val minimum = requireNotNull(volumeLevel(2, 14, min = 2))
        assertEquals(0f, minimum.fraction, 0f)
        assertFalse(minimum.canStep(-1))
        assertEquals(.5f, requireNotNull(volumeLevel(8, 14, min = 2)).fraction, 0f)
        assertEquals(1f, requireNotNull(volumeLevel(14, 14, min = 2)).fraction, 0f)
        assertTrue(volumeLevel(254, 255).canStep(1))
    }

    @Test fun watchModelAndHardwareAddressAreNotHeadphoneNames() {
        for (raw in listOf(null, "  ", " Unknown ", "null", "TicWatch", "00:11:22:aa:bb:cc")) {
            assertNull(mediaOutputName(raw, "TicWatch"))
        }
        assertEquals("耳机 Pro", mediaOutputName("  耳机 Pro  ", "TicWatch"))
    }
}

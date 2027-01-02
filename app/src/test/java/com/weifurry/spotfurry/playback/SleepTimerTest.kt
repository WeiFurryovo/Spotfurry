package com.weifurry.spotfurry.playback

import org.junit.Assert.*
import org.junit.Test

class SleepTimerTest {

    @Test
    fun endOfTrackConsumesExactlyOnce() {
        val controller = SleepTimerController(clock = { 1_000L })
        assertEquals(SleepTimerState.Off, controller.state.value)
        assertFalse(controller.consumeEndOfTrack())

        controller.schedule(SleepTimerPreset.END_OF_TRACK) {
            fail("EndOfTrack should not fire timer callback directly")
        }
        assertEquals(SleepTimerState.EndOfTrack, controller.state.value)
        assertTrue(controller.state.value.active)
        assertNull(controller.remainingMs())

        assertTrue(controller.consumeEndOfTrack())
        assertEquals(SleepTimerState.Off, controller.state.value)
        assertFalse(controller.consumeEndOfTrack())
    }

    @Test
    fun countdownTracksRemainingAndCancelsCleanly() {
        var now = 10_000L
        var expired = 0
        val dispatcher = kotlinx.coroutines.Dispatchers.Unconfined
        val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + dispatcher)
        val controller = SleepTimerController(scope = scope, clock = { now })

        controller.schedule(SleepTimerPreset.FIVE_MIN) { expired++ }
        val state = controller.state.value as SleepTimerState.Countdown
        assertEquals(10_000L + 5 * 60_000L, state.endElapsedMs)
        assertEquals(5 * 60_000L, controller.remainingMs(now))

        now += 65_000L
        assertEquals(5 * 60_000L - 65_000L, controller.remainingMs(now))

        controller.cancel()
        assertEquals(SleepTimerState.Off, controller.state.value)
        assertNull(controller.remainingMs(now))
        assertEquals(0, expired)
    }

    @Test
    fun countdownExpiresWhenClockReachesDeadline() {
        var now = 1_000L
        var expired = 0
        val scope = kotlinx.coroutines.CoroutineScope(
            kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Unconfined
        )
        val controller = SleepTimerController(scope = scope, clock = { now })

        // Advance clock inside first check by scheduling with clock that jumps past end on second read.
        var reads = 0
        val jumping = SleepTimerController(scope = scope, clock = {
            reads++
            if (reads == 1) 1_000L else 1_000L + 10 * 60_000L
        })
        jumping.schedule(SleepTimerPreset.FIVE_MIN) { expired++ }
        assertEquals(1, expired)
        assertEquals(SleepTimerState.Off, jumping.state.value)
        controller.cancel()
    }

    @Test
    fun formatRemainingFormatsMinutesAndHours() {
        assertEquals("00:00", formatSleepRemaining(0L))
        assertEquals("00:01", formatSleepRemaining(1L))
        assertEquals("00:59", formatSleepRemaining(59_000L))
        assertEquals("05:00", formatSleepRemaining(5 * 60_000L))
        assertEquals("1:00:00", formatSleepRemaining(60 * 60_000L))
        assertEquals("1:05:09", formatSleepRemaining((3600 + 309) * 1_000L))
    }
}

package com.weifurry.spotfurry.audio

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class ContinuationTest {
    @Test fun lowerThresholdIsOnlyForTheInitialNormalSpeedBuffer() {
        assertFalse(canStartContinuation(499_999L, 1f, false))
        assertTrue(canStartContinuation(500_000L, 1f, false))
        assertFalse(canStartContinuation(800_000L, 1f, true))
        assertFalse(canStartContinuation(800_000L, 1.5f, false))
        assertFalse(canStartContinuation(800_000L, .5f, false))
    }

    @Test fun handoffCanOnlyClaimItsOwnTransportOnceAndReleaseCannotReachItInFlight() {
        val released = mutableListOf<Any>()
        val idle = IdleTransport<Any> { released += it }
        val controller = Any()
        idle.park(1, controller)
        assertSame(controller, idle.take(1))
        assertNull(idle.take(1))
        idle.clear()
        assertTrue(released.isEmpty())
        idle.park(2, controller)
        assertNull(idle.take(1))
        assertEquals(listOf(controller), released)
    }

    @Test fun oldDisconnectCannotRemoveANewerConnectionAndCleanupIsIdempotent() {
        val released = mutableListOf<Any>()
        val idle = IdleTransport<Any> { released += it }
        val old = Any()
        val fresh = Any()
        idle.park(1, old)
        idle.park(2, fresh)
        idle.disconnected(old)
        assertEquals(listOf(old), released)
        idle.disconnected(fresh)
        idle.clear()
        assertNull(idle.take(2))
        assertEquals(listOf(old, fresh), released)
    }

    @Test fun noActiveOwnerMeansColdStart() {
        var releases = 0
        val idle = IdleTransport<Any> { releases++ }
        idle.park(8, Any())
        assertNull(idle.take(null))
        assertEquals(1, releases)
    }

    @Test fun reportUsesTheFirstMatchingPlaybackAndAudioCallbacks() {
        var clock = 2_000L
        val probe = ContinuationProbe { clock }
        probe.ended()
        clock += 12
        probe.starting(4)
        clock += 441
        probe.playing(3)
        assertNull(probe.latest.value)
        probe.playing(4)
        clock += 51
        probe.playing(4)
        probe.advancing(3)
        assertEquals(ContinuationTiming(12, 441), probe.latest.value)
        probe.advancing(4)
        clock += 400
        probe.advancing(4)
        assertEquals(ContinuationTiming(12, 441, 51), probe.latest.value)
        assertEquals(504L, probe.latest.value?.totalMs)
    }

    @Test fun firstAcceptedStartOwnsThePreparationOutcomeThroughAudioOutput() {
        var clock = 0L
        val probe = ContinuationProbe { clock }
        probe.ended()
        clock += 7
        probe.starting(1, AheadStatus.READY)
        probe.starting(1, AheadStatus.FAILED)
        probe.starting(2, AheadStatus.LATE)
        clock += 20
        probe.playing(2)
        assertNull(probe.latest.value)
        probe.playing(1)
        assertEquals(ContinuationTiming(7, 20, ahead = AheadStatus.READY), probe.latest.value)
        clock += 3
        probe.advancing(1)
        assertEquals(ContinuationTiming(7, 20, 3, AheadStatus.READY), probe.latest.value)
    }

    @Test fun replacementAndCancellationDoNotLeakPreparationOutcomes() {
        var clock = 0L
        val probe = ContinuationProbe { clock }
        probe.ended()
        probe.starting(1, AheadStatus.LATE)
        probe.playing(1)
        assertEquals(AheadStatus.LATE, probe.latest.value?.ahead)
        probe.ended()
        probe.starting(2, AheadStatus.FAILED)
        clock += 8
        probe.playing(2)
        probe.advancing(1)
        assertEquals(ContinuationTiming(0, 8, ahead = AheadStatus.FAILED), probe.latest.value)
        probe.cancel()
        probe.ended()
        probe.starting(3)
        probe.advancing(2)
        probe.playing(3)
        assertEquals(AheadStatus.COLD, probe.latest.value?.ahead)
    }

    @Test fun publishingOutputDoesNotCancelAReentrantStart() = runBlocking {
        val probe = ContinuationProbe { 0L }
        probe.ended()
        probe.starting(1, AheadStatus.READY)
        probe.playing(1)
        val observer = launch(Dispatchers.Unconfined) {
            probe.latest.first { it?.outputMs != null }
            probe.ended()
            probe.starting(2, AheadStatus.LATE)
        }
        probe.advancing(1)
        assertTrue(observer.isCompleted)
        probe.playing(2)
        assertEquals(ContinuationTiming(0, 0, ahead = AheadStatus.LATE), probe.latest.value)
    }

    @Test fun explicitChangesAndInterruptionsCannotFabricateAnAutomaticSample() {
        var clock = 0L
        val probe = ContinuationProbe { clock }
        probe.starting(1)
        probe.playing(1)
        probe.advancing(1)
        assertNull(probe.latest.value)
        probe.ended()
        probe.starting(2)
        probe.cancel()
        probe.playing(2)
        assertNull(probe.latest.value)
        probe.ended()
        clock += 10
        probe.starting(3)
        clock += 100
        probe.playing(3)
        probe.cancel()
        clock += 100_000
        probe.advancing(3)
        assertEquals(ContinuationTiming(10, 100), probe.latest.value)
    }
}

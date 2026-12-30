package com.weifurry.spotfurry.audio

import org.junit.Assert.*
import org.junit.Test

class AheadSlotTest {
    private data class Key(val slot: Int)
    private val released = mutableListOf<Any>()
    private val slot = AheadSlot<Key, Any> { released.add(it) }
    private val plan = Key(1)
    private val media = Any()

    @Test fun completedItemTransfersOnceAndSurvivesTeardown() {
        slot.begin(plan, media)
        slot.completed(media)
        val pick = slot.take(plan)
        assertEquals(AheadStatus.READY, pick.status)
        assertSame(media, pick.item)
        slot.clear()
        assertTrue(released.isEmpty())
        assertEquals(AheadStatus.COLD, slot.take(plan).status)
    }

    @Test fun matchingByValueIsNotEnough() {
        slot.begin(plan, media)
        slot.completed(media)
        val pick = slot.take(Key(1))
        assertEquals(AheadStatus.COLD, pick.status)
        assertNull(pick.item)
        assertEquals(listOf(media), released)
    }

    @Test fun noWaitOnIncompleteItemAndLateCallbackCannotReviveIt() {
        slot.begin(plan, media)
        val pick = slot.take(plan)
        assertEquals(AheadStatus.LATE, pick.status)
        assertNull(pick.item)
        slot.completed(media)
        assertNull(slot.take(plan).item)
        assertEquals(listOf(media), released)
    }

    @Test fun errorsAreNotSuccessAndNeverDisposeTwice() {
        slot.begin(plan, media)
        slot.failed(plan)
        slot.completed(media)
        assertTrue(slot.matches(plan))
        assertNull(slot.value)
        assertEquals(AheadStatus.FAILED, slot.take(plan).status)
        assertEquals(listOf(media), released)
    }

    @Test fun oldCallbacksCannotPrepareOrFailTheReplacement() {
        val newPlan = Key(1)
        val other = Any()
        slot.begin(plan, media)
        slot.begin(newPlan, other)
        slot.completed(media)
        slot.failed(plan)
        assertSame(other, slot.value)
        assertEquals(AheadStatus.LATE, slot.take(newPlan).status)
        assertEquals(listOf(media, other), released)
    }

    @Test fun missingTargetCancelsAReadyItem() {
        slot.begin(plan, media)
        slot.completed(media)
        assertNull(slot.take(null).item)
        slot.clear()
        assertEquals(listOf(media), released)
    }

    @Test fun preparationFollowsActualPositionAndSkipsUnknownLengthOrTooLate() {
        assertEquals(92_000L, aheadDelayMs(100_000, 0, 1f))
        assertEquals(0L, aheadDelayMs(100_000, 92_000, 1f))
        assertEquals(0L, aheadDelayMs(2_000, 1_000, 1f))
        assertNull(aheadDelayMs(200, 100, 1f))
        assertNull(aheadDelayMs(3_000, 3_000, 1f))
        assertNull(aheadDelayMs(0, 0, 1f))
        assertNull(aheadDelayMs(4_000, -1, 1f))
        assertNull(aheadDelayMs(4_000, 0, 2f))
    }
}

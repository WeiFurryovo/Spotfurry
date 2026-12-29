package com.weifurry.spotfurry.playback

import com.weifurry.spotfurry.data.spotify.SEARCH_LIMIT
import com.weifurry.spotfurry.data.spotify.SpotifyLibrarySong
import com.weifurry.spotfurry.data.spotify.TrackSearchPage
import com.weifurry.spotfurry.presentation.model.RepeatMode
import java.io.IOException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.*
import org.junit.Test

class WatchQueueControllerTest {
    private fun song(n: Int) = SpotifyLibrarySong(n.toString().padStart(22, '0'), "Fixture", "Artist", true)

    private fun page(vararg ids: Int, offset: Int = 0, more: Boolean = false) = WatchQueuePage.search(
        "fixture", false, offset, TrackSearchPage(ids.map { song(it) }, if (more) offset + SEARCH_LIMIT else null)
    )

    // The publisher and the command receipt are independent, as they are in the service.
    private class Fixture(val hub: PlaybackCoordinator, val first: WatchQueuePage) : AuthorizedSpotifyPlayer {
        val queue = hub.queue
        val view get() = checkNotNull(queue.view.value)
        val metadata = mutableListOf<SpotifyLibrarySong>()
        val starts = mutableListOf<String>()
        private val selectedAccount = 4L
        var account = selectedAccount
        var permitted = true
        var connect: suspend () -> Unit = {}
        var receipt: suspend (String) -> WatchStartResult = { publish(it); WatchStartResult.Playing }
        var load: QueuePageLoader = { _, offset, _ -> error("Unexpected page $offset") }
        val router = SpotifyTrackRouter({ account }, { Access.GRANTED }, hub, this)
        val ports = QueuePorts(router, selectedAccount, { account == selectedAccount },
            { feed, offset, valid -> load(feed, offset, valid) }, { metadata += it })
        val publisher: PlaybackCoordinator.Publisher = hub.Publisher(
            WatchSource.PLAYPLAY, { clear() }, { phase(WatchPhase.PAUSED) }
        )

        fun clear() = publisher.update(null)

        fun publish(id: String, phase: WatchPhase = WatchPhase.PLAYING) {
            clear() // Even another occurrence of the same catalog ID needs a fresh session.
            publisher.update(WatchTrack(phase, "Fixture", "Artist", 0L, 1000L, id))
        }

        fun phase(value: WatchPhase) = publisher.update(checkNotNull(hub.active.value).track.copy(phase = value))

        override fun canStart(trackId: String, account: Long) = permitted && account == this.account
        override suspend fun requestStart(trackId: String, account: Long, current: () -> Boolean): WatchStartResult {
            connect()
            if (!current()) return WatchStartResult.Changed
            assertEquals(this.account, account)
            starts += trackId
            return receipt(trackId)
        }

        fun selection(index: Int) = checkNotNull(first.select(index)).let { SpotifySelection(it.song, selectedAccount, it) }
        suspend fun play(index: Int = 0, current: () -> Boolean = { true }) = queue.play(selection(index), ports, current)
        suspend fun start(index: Int = 0): Long {
            assertEquals(WatchStartResult.Playing, play(index))
            yield()
            return view.session
        }
    }

    private fun CoroutineScope.fixture(first: WatchQueuePage = page(0, 1, 2)) = Fixture(PlaybackCoordinator(this), first)

    // Commands launch on runBlocking's event loop and in turn enqueue a preview. No sleeps or Android main.
    private suspend fun settle() { yield(); yield() }

    @Test fun firstTapWaitsForBothReceiptAndLiveSessionAndUsesTheActualPhase() = runBlocking {
        val f = fixture()
        f.connect = { assertEquals(WatchStartResult.Busy, f.play(2)) }
        f.receipt = { id ->
            assertEquals(listOf(song(1)), f.metadata)
            f.publish(id, WatchPhase.WAITING)
            assertNull(f.queue.view.value)
            f.phase(WatchPhase.PAUSED)
            assertNull(f.queue.view.value)
            WatchStartResult.Playing
        }
        assertEquals(WatchStartResult.Paused, f.play(1))
        yield()
        assertEquals(f.publisher.liveId, f.view.session)
        assertEquals(f.first.sourceKey, f.view.sourceKey)
        assertEquals(1, f.view.current.slot)
        assertEquals(listOf(2), f.view.upcoming.map { it.slot })
        assertFalse(f.queue.naturalEnd(f.view.session))
        assertEquals(listOf(song(1).id), f.starts)
    }

    @Test fun missingWrongOrPreparingSessionCannotTurnASuccessReceiptIntoAHighlight() = runBlocking {
        val f = fixture()
        f.receipt = { WatchStartResult.Playing }
        assertEquals(WatchStartResult.Stopped, f.play())
        assertNull(f.queue.view.value)
        f.receipt = { f.publish(song(1).id); WatchStartResult.Playing } // Same title, different ID.
        assertEquals(WatchStartResult.Stopped, f.play())
        assertNull(f.queue.view.value)
        f.clear()
        f.receipt = { f.publish(it, WatchPhase.WAITING); WatchStartResult.Paused }
        assertEquals(WatchStartResult.Stopped, f.play())
        assertNull(f.queue.view.value)
    }

    @Test fun sameSongByAnotherPublisherCannotAdoptTheOldReceipt() = runBlocking {
        val f = fixture()
        f.receipt = { id ->
            f.publish(id)
            f.publish(id)
            WatchStartResult.Playing
        }
        assertEquals(WatchStartResult.Stopped, f.play())
        assertNull(f.queue.view.value)
        assertNotNull(f.publisher.liveId)
    }

    @Test fun aSingleSongWithoutAQueueCannotDisplaceAnActiveOwner() = runBlocking {
        val f = fixture()
        val session = f.start()
        val single = SpotifySelection(song(2), f.account)
        assertEquals(WatchStartResult.Busy, f.queue.play(single, f.ports) { true })
        assertEquals(session, f.view.session)
    }

    @Test fun aPublishedTrackWithoutAConfirmedReceiptDoesNotCreateAQueue() = runBlocking {
        for (result in listOf(WatchStartResult.Failed(7), WatchStartResult.NoStatus, WatchStartResult.CommandTimeout)) {
            val f = fixture()
            f.receipt = { f.publish(it); result }
            assertEquals(result, f.play())
            assertNotNull(f.hub.active.value)
            assertNull(f.queue.view.value)
            assertFalse(f.queue.owns(checkNotNull(f.publisher.liveId)))
        }
    }

    @Test fun aLateSuccessAfterAccountChangeCannotBindTheNewSessionToTheOldQueue() = runBlocking {
        val f = fixture()
        val old = f.start()
        f.receipt = { id ->
            f.publish(id)
            f.account++
            f.queue.accountChanged()
            WatchStartResult.Playing
        }
        assertEquals(WatchStartResult.Changed, f.play(1))
        assertNotEquals(old, f.publisher.liveId)
        assertFalse(f.queue.owns(checkNotNull(f.publisher.liveId)))
        assertNull(f.queue.view.value)
    }

    @Test fun onlyAnAuthorizedQueueSwitchCanReplaceTheOwnerAndPermissionIsRechecked() = runBlocking {
        val f = fixture()
        val old = f.start()
        val pick = f.selection(1)
        assertEquals(SpotifyWatchAccess.BUSY, f.router.watchAccess(SpotifySelection(pick.song, pick.account)))
        assertEquals(SpotifyWatchAccess.READY, f.router.watchAccess(pick))
        assertFalse(f.queue.canReplace(old))
        assertEquals(WatchStartResult.Busy, f.router.requestOnWatch(pick) { true })
        assertEquals(WatchStartResult.Changed, f.router.requestOnWatch(pick, old) { true })
        f.permitted = false
        assertEquals(WatchStartResult.Rejected, f.play(1))
        f.permitted = true
        f.connect = { assertTrue(f.queue.canReplace(old)); f.permitted = false }
        assertEquals(WatchStartResult.Changed, f.play(1))
        assertEquals(old, f.view.session)
        assertEquals(listOf(song(0).id), f.starts)
        f.connect = {}
        f.permitted = true
        assertNotEquals(old, f.start(1))
        assertEquals(1, f.view.current.slot)
    }

    @Test fun failedSkipOrSameSessionReceiptKeepsTheOldOccurrenceSelectedAndUnlocksRetry() = runBlocking {
        val f = fixture(page(0, 0))
        val old = f.start()
        for (result in listOf(WatchStartResult.Failed(), WatchStartResult.NoStatus, WatchStartResult.Playing)) {
            f.receipt = { result }
            f.queue.next(old)
            settle()
            assertEquals(old, f.view.session)
            assertEquals(0, f.view.current.slot)
            assertNotNull(f.view.message)
            assertFalse(f.view.busy)
        }
        f.receipt = { f.publish(it); WatchStartResult.Playing }
        f.queue.next(old)
        settle()
        assertNotEquals(old, f.view.session)
        assertEquals(1, f.view.current.slot)
        assertNull(f.view.message)
    }

    @Test fun queueTapWinsOverDoubleTapsAndConcurrentEndThenPreviousUsesTheChosenSlot() = runBlocking {
        val f = fixture(page(0, 1, 0))
        val old = f.start()
        f.queue.select(old, 99)
        assertFalse(f.view.busy)
        f.queue.select(old, 2)
        assertTrue(f.view.busy)
        f.queue.select(old, 1)
        f.queue.next(old)
        f.queue.previous(old)
        assertEquals(WatchStartResult.Busy, f.play(1))
        assertTrue(f.queue.naturalEnd(old))
        assertFalse(f.queue.naturalEnd(old))
        settle()
        assertEquals(listOf(song(0).id, song(0).id), f.starts)
        assertEquals(2, f.view.current.slot)
        assertTrue(f.view.canPrevious)
        f.queue.previous(f.view.session)
        settle()
        assertEquals(1, f.view.current.slot)
        assertEquals(song(1).id, f.starts.last())
    }

    @Test fun staleButtonsAndEndEventsCannotControlANewerSessionOrAnotherSource() = runBlocking {
        val f = fixture()
        val old = f.start()
        val fresh = f.start(1)
        val before = f.view
        f.queue.select(old, 2)
        f.queue.previous(old)
        f.queue.next(old)
        f.queue.toggleShuffle(old)
        f.queue.cycleRepeat(old)
        assertFalse(f.queue.naturalEnd(old))
        settle()
        assertEquals(before, f.view)
        val other = f.hub.Publisher(WatchSource.DOCUMENT, { fail("wrong owner stopped") }, {})
        other.update(checkNotNull(f.hub.active.value).track)
        assertNull(f.queue.view.value)
        assertFalse(f.queue.naturalEnd(fresh))
        assertEquals(WatchStartResult.Busy, f.play(2))
        assertEquals(WatchSource.DOCUMENT, f.hub.active.value?.source)
        assertEquals(listOf(song(0).id, song(1).id), f.starts)
    }

    @Test fun chooserIsRequiredUntilDispatchButSleepAfterDispatchDoesNotLoseTheReceiptOrQueue() = runBlocking {
        val f = fixture(page(0, 1))
        var visible = true
        f.connect = { visible = false }
        assertEquals(WatchStartResult.Changed, f.play { visible })
        assertTrue(f.starts.isEmpty())
        visible = true
        f.connect = {}
        val chooser = launch(start = CoroutineStart.LAZY) { f.play { visible } }
        f.receipt = { id ->
            f.publish(id, WatchPhase.WAITING)
            visible = false
            chooser.cancel()
            yield()
            f.phase(WatchPhase.PLAYING)
            WatchStartResult.Playing
        }
        chooser.start()
        chooser.join()
        settle()
        assertTrue(chooser.isCancelled)
        assertEquals(0, f.view.current.slot)
        assertEquals(listOf(song(0).id), f.starts)
        f.receipt = { f.publish(it); WatchStartResult.Playing }
        val playing = f.view.session
        assertTrue(f.queue.naturalEnd(playing))
        assertTrue(f.queue.ending(playing))
        assertFalse(f.queue.naturalEnd(playing))
        settle()
        assertEquals(listOf(song(0).id, song(1).id), f.starts)
        assertFalse(f.view.canNext)
        assertFalse(f.queue.naturalEnd(f.view.session))
    }

    @Test fun progressFocusPauseUserStopAndHeadphoneInterruptionAreNotNaturalEndEvents() = runBlocking {
        val f = fixture()
        val id = f.start()
        val track = checkNotNull(f.hub.active.value).track
        f.publisher.update(track.copy(positionMs = track.durationMs))
        settle()
        assertEquals(id, f.view.session)
        f.hub.pause(id)
        assertFalse(f.queue.naturalEnd(id))
        settle()
        assertEquals(WatchPhase.PAUSED, f.hub.active.value?.track?.phase)
        f.phase(WatchPhase.PLAYING)
        f.hub.stop(id)
        settle()
        assertNull(f.queue.view.value)
        val second = f.start()
        f.clear() // Route loss: the service publishes null without reporting an end.
        assertFalse(f.queue.naturalEnd(second))
        settle()
        assertNull(f.queue.view.value)
        assertEquals(listOf(song(0).id, song(0).id), f.starts)
    }

    @Test fun anEndLosesToStopAndAFailedAutomaticStartRetiresOnlyTheEndedOwner() = runBlocking {
        val f = fixture()
        val first = f.start()
        assertTrue(f.queue.naturalEnd(first))
        f.hub.stop(first)
        settle()
        assertEquals(listOf(song(0).id), f.starts)
        assertNull(f.queue.view.value)
        val second = f.start()
        f.receipt = { WatchStartResult.Headphones }
        assertTrue(f.queue.naturalEnd(second))
        settle()
        assertEquals(listOf(song(0).id, song(0).id, song(1).id), f.starts)
        assertNull(f.hub.active.value)
        assertNull(f.queue.view.value)
    }

    @Test fun failedPreviewAndManualPageLoadCanRetryWithoutSkippingOrChangingTheHighlight() = runBlocking {
        val f = fixture(page(0, more = true))
        var offline = true
        f.load = { feed, offset, valid ->
            assertTrue(valid())
            assertEquals(f.first.sourceKey, feed.key)
            assertEquals(SEARCH_LIMIT, offset)
            if (offline) throw IOException("offline")
            page(1, 2, offset = offset)
        }
        val old = f.start()
        assertTrue(f.view.canNext)
        assertTrue(f.view.upcoming.isEmpty())
        assertNotNull(f.view.message)
        f.queue.next(old)
        settle()
        assertEquals(old, f.view.session)
        assertFalse(f.view.busy)
        assertNotNull(f.view.message)
        assertEquals(listOf(song(0).id), f.starts)
        offline = false
        f.queue.next(old)
        settle()
        assertEquals(SEARCH_LIMIT, f.view.current.slot)
        assertEquals(listOf(song(0).id, song(1).id), f.starts)
        assertEquals(listOf(SEARCH_LIMIT + 1), f.view.upcoming.map { it.slot })
        assertNull(f.view.message)
    }

    @Test fun evenBriefFocusLossWhileReadingInvalidatesTheSkipAndDiscardsTheLatePage() = runBlocking {
        val f = fixture(page(2, offset = SEARCH_LIMIT))
        val old = f.start()
        f.load = { _, offset, valid ->
            assertEquals(0, offset)
            assertTrue(valid())
            f.hub.pause(old)
            f.phase(WatchPhase.PLAYING)
            assertFalse(valid())
            page(0, more = true)
        }
        f.queue.previous(old)
        settle()
        assertEquals(old, f.view.session)
        assertEquals(listOf(song(2).id), f.starts)
        f.load = { _, _, _ -> page(1, more = true) }
        f.queue.previous(old)
        settle()
        assertEquals(listOf(song(2).id, song(1).id), f.starts)
        assertEquals(0, f.view.current.slot)
    }

    @Test fun stoppingCancelsTheInFlightPageReadAndAllowsAnotherSelection() = runBlocking {
        val f = fixture(page(1, offset = SEARCH_LIMIT))
        val old = f.start()
        var fetching = false
        f.load = { _, _, _ ->
            fetching = true
            try { kotlinx.coroutines.awaitCancellation() } finally { fetching = false }
        }
        f.queue.previous(old)
        yield()
        assertTrue(fetching)
        f.hub.stop(old)
        settle()
        assertFalse(fetching)
        assertNotEquals(old, f.start())
    }

    @Test fun accountChangeDuringPageReadDropsTheQueueAndStaleSelectionCannotRestartIt() = runBlocking {
        val f = fixture(page(1, offset = SEARCH_LIMIT))
        val old = f.start()
        f.load = { _, _, valid ->
            f.account++
            f.queue.accountChanged()
            assertFalse(valid())
            page(0, more = true)
        }
        f.queue.previous(old)
        settle()
        assertNull(f.queue.view.value)
        assertFalse(f.queue.owns(old))
        assertFalse(f.queue.naturalEnd(old))
        f.hub.stop(old)
        assertEquals(WatchStartResult.Changed, f.play())
        assertEquals(listOf(song(1).id), f.starts)
    }

    @Test fun automaticHandoffUsesResolvedSlotEvenIfLookaheadIsStillLoading() = runBlocking {
        val f = fixture(page(0, more = true))
        var firstPageReads = 0
        var waiting = false
        f.load = { _, offset, _ ->
            if (offset == SEARCH_LIMIT) {
                firstPageReads++
                page(1, offset = offset, more = true)
            } else {
                waiting = true
                kotlinx.coroutines.awaitCancellation()
            }
        }
        val old = f.start()
        settle()
        assertTrue(waiting)
        assertFalse(f.queue.automatic(old))
        assertTrue(f.queue.naturalEnd(old))
        assertTrue(f.queue.automatic(old))
        settle()
        assertFalse(f.queue.automatic(old))
        assertEquals(SEARCH_LIMIT, f.view.current.slot)
        assertEquals(listOf(song(0).id, song(1).id), f.starts)
        assertEquals(1, firstPageReads)
        f.clear()
    }

    @Test fun endDuringAnExplicitNextIsNotLabeledAsAutomatic() = runBlocking {
        val f = fixture()
        val id = f.start()
        f.queue.next(id)
        assertTrue(f.queue.naturalEnd(id))
        assertTrue(f.queue.ending(id))
        assertFalse(f.queue.automatic(id))
        settle()
        assertEquals(listOf(song(0).id, song(1).id), f.starts)
    }

    @Test fun shuffleKeepsTheCurrentSlotAndRepeatModesCarryAcrossConfirmedStarts() = runBlocking {
        val f = fixture()
        val last = f.start(2)
        f.queue.toggleShuffle(last)
        settle()
        assertTrue(f.view.shuffle)
        assertEquals(2, f.view.current.slot)
        assertEquals(listOf(0, 1), f.view.upcoming.map { it.slot }.sorted())
        f.queue.toggleShuffle(last)
        f.queue.cycleRepeat(last)
        settle()
        assertFalse(f.view.shuffle)
        assertEquals(RepeatMode.Queue, f.view.repeat)
        assertEquals(listOf(song(2).id), f.starts)
        assertTrue(f.queue.naturalEnd(last))
        settle()
        assertEquals(0, f.view.current.slot)
        assertEquals(RepeatMode.Queue, f.view.repeat)
        val first = f.view.session
        f.queue.cycleRepeat(first)
        settle()
        assertTrue(f.queue.naturalEnd(first))
        settle()
        assertNotEquals(first, f.view.session)
        assertEquals(0, f.view.current.slot)
        assertEquals(RepeatMode.Track, f.view.repeat)
        f.queue.next(f.view.session)
        settle()
        assertEquals(1, f.view.current.slot)
        f.queue.cycleRepeat(f.view.session)
        settle()
        assertEquals(RepeatMode.Off, f.view.repeat)
        assertEquals(listOf(2, 0, 0, 1).map { song(it).id }, f.starts)
    }
}

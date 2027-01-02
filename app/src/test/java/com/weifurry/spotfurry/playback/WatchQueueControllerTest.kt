package com.weifurry.spotfurry.playback

import com.weifurry.spotfurry.connect.ReceiverAction
import com.weifurry.spotfurry.connect.WatchReceiverPlayback
import com.weifurry.spotfurry.connect.eligible
import com.weifurry.spotfurry.data.spotify.LibraryBinding
import com.weifurry.spotfurry.data.spotify.LibraryOrigin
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

    private val local = LibraryBinding(LibraryOrigin.LOCAL, 4L)

    private fun page(
        vararg ids: Int, offset: Int = 0, more: Boolean = false, binding: LibraryBinding? = null
    ) = WatchQueuePage.search(
        "fixture", false, offset, TrackSearchPage(ids.map { song(it) }, if (more) offset + SEARCH_LIMIT else null, binding)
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
        var onAccess: (String) -> Unit = {}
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

        override fun canStart(trackId: String, account: Long): Boolean {
            onAccess(trackId)
            return permitted && account == this.account
        }
        override suspend fun requestStart(trackId: String, account: Long, current: () -> Boolean): WatchStartResult {
            connect()
            if (!current()) return WatchStartResult.Changed
            assertEquals(this.account, account)
            starts += trackId
            return receipt(trackId)
        }

        fun receiver(
            current: () -> Boolean = { true }, owner: () -> Long? = { publisher.liveId },
            advancing: () -> Boolean = { true }, safeOutput: () -> Boolean = { true },
            resume: (Long) -> Boolean = { error("Unexpected resume") }
        ) = WatchReceiverPlayback(hub, checkNotNull(queue.connectLease.value), current, owner,
            { 275L }, advancing, safeOutput, resume)

        fun selection(index: Int) = checkNotNull(first.select(index)).let {
            val binding = first.feed.binding ?: LibraryBinding(LibraryOrigin.WEB, selectedAccount)
            SpotifySelection(it.song, selectedAccount, it, binding)
        }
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

    @Test fun webAndUnboundQueuesCannotBorrowTheSameNumberedLocalAccount() = runBlocking {
        val web = local.copy(origin = LibraryOrigin.WEB)
        assertNull(WatchQueueLease(web).eligible(true, local.generation))
        for (binding in listOf(null, web)) {
            val f = fixture(page(0, 1, binding = binding))
            f.start()
            assertNull(f.queue.connectLease.value)
        }
        val f = fixture()
        val single = SpotifySelection(song(0), f.account, binding = local)
        assertEquals(WatchStartResult.Playing, f.queue.play(single, f.ports) { true })
        assertNull(f.queue.connectLease.value) // A chooser binding alone is not a bound queue.
    }

    @Test fun localLeaseWaitsForConfirmationAndRequiresAnEnabledMatchingRevision() = runBlocking {
        val binding = local.copy(generation = 71L) // Independent of the Web account in QueuePorts.
        val f = fixture(page(0, binding = binding))
        assertNull(f.queue.connectLease.value.eligible(true, binding.generation))
        f.receipt = { f.publish(it); WatchStartResult.NoStatus }
        assertEquals(WatchStartResult.NoStatus, f.play())
        assertNull(f.queue.connectLease.value)
        f.clear()
        f.receipt = {
            f.publish(it, WatchPhase.PAUSED)
            assertNull(f.queue.connectLease.value)
            WatchStartResult.Playing
        }
        assertEquals(WatchStartResult.Paused, f.play())
        val lease = checkNotNull(f.queue.connectLease.value)
        assertEquals(binding, lease.owner)
        var enabled = true
        var revision: Long? = binding.generation
        val receiver = f.receiver(current = { f.queue.connectLease.value.eligible(enabled, revision) === lease })
        assertEquals(WatchPhase.PAUSED, receiver.snapshot()?.phase)
        enabled = false
        assertNull(receiver.snapshot())
        assertFalse(receiver.execute(f.view.session, ReceiverAction.Resume))
        enabled = true
        revision = null
        assertNull(receiver.snapshot())
        revision = f.account
        assertNull(receiver.snapshot())
        revision = binding.generation
        assertSame(lease, f.queue.connectLease.value.eligible(enabled, revision))
        assertEquals(f.view.session, receiver.snapshot()?.session)
    }

    @Test fun remoteNextAcrossPagesKeepsTheLeaseButNotCommandsForTheSameSongInAnOldSession() = runBlocking {
        val f = fixture(page(0, more = true, binding = local))
        f.load = { feed, offset, valid ->
            assertTrue(valid())
            assertEquals(local, feed.binding)
            assertEquals(SEARCH_LIMIT, offset)
            page(0, 2, offset = offset, binding = local)
        }
        val old = f.start()
        val lease = checkNotNull(f.queue.connectLease.value)
        val receiver = f.receiver()
        assertEquals(listOf(song(0), song(2)), receiver.snapshot()?.upcoming)
        assertFalse(receiver.execute(old, ReceiverAction.Previous))
        f.receipt = {
            f.publish(it)
            // The connection survives the handoff; no commands may act before the new receipt.
            assertSame(lease, f.queue.connectLease.value)
            assertNull(receiver.snapshot())
            assertFalse(receiver.execute(checkNotNull(f.publisher.liveId), ReceiverAction.Pause))
            WatchStartResult.Playing
        }
        assertTrue(receiver.execute(old, ReceiverAction.Next))
        assertTrue(f.view.busy)
        assertFalse(receiver.execute(old, ReceiverAction.Next))
        settle()
        val fresh = f.view.session
        assertNotEquals(old, fresh)
        assertSame(lease, f.queue.connectLease.value)
        assertEquals(SEARCH_LIMIT, f.view.current.slot)
        assertEquals(song(0), receiver.snapshot()?.song)
        assertFalse(receiver.execute(old, ReceiverAction.Pause))
        assertFalse(receiver.execute(old, ReceiverAction.Next))
        assertFalse(receiver.execute(old, ReceiverAction.Options(shuffle = true)))
        assertFalse(f.view.shuffle)
        assertTrue(f.queue.naturalEnd(fresh))
        settle()
        assertSame(lease, f.queue.connectLease.value)
        assertEquals(song(2), receiver.snapshot()?.song)
        assertFalse(receiver.execute(f.view.session, ReceiverAction.Next))
        assertTrue(receiver.execute(f.view.session, ReceiverAction.Previous))
        settle()
        assertSame(lease, f.queue.connectLease.value)
        assertEquals(listOf(0, 0, 2, 0).map { song(it).id }, f.starts)
    }

    @Test fun explicitReselectionRotatesTheLeaseEvenForTheSameSongAndStopRevokesIt() = runBlocking {
        val f = fixture(page(0, 1, binding = local))
        f.start()
        val old = checkNotNull(f.queue.connectLease.value)
        val stale = f.receiver()
        val id = f.start()
        val fresh = checkNotNull(f.queue.connectLease.value)
        assertEquals(old.owner, fresh.owner)
        assertNotSame(old, fresh)
        assertNull(stale.snapshot())
        assertFalse(stale.execute(id, ReceiverAction.Pause))
        val receiver = f.receiver()
        assertEquals(WatchPhase.PLAYING, receiver.snapshot()?.phase)
        f.hub.stop(id)
        assertNull(f.queue.connectLease.value)
        assertNull(receiver.snapshot())
        assertFalse(receiver.execute(id, ReceiverAction.Resume))
    }

    @Test fun accountInvalidationBlocksCommandsBeforeTheQueueIsRetired() = runBlocking {
        val f = fixture(page(0, 1, binding = local))
        val id = f.start()
        val receiver = f.receiver()
        f.account++
        assertNull(receiver.snapshot())
        assertFalse(receiver.execute(id, ReceiverAction.Next))
        f.queue.accountChanged()
        assertNull(f.queue.connectLease.value)
        assertNull(f.queue.view.value)
        assertEquals(listOf(song(0).id), f.starts)
    }

    @Test fun revokeDuringRemoteSkipBlocksDispatchButDoesNotDisableTheWatchButtons() = runBlocking {
        val f = fixture(page(0, 1, binding = local))
        val id = f.start()
        val receiver = f.receiver()
        var permitted = true
        f.connect = { permitted = false }
        assertTrue(receiver.execute(id, ReceiverAction.Next) { permitted })
        settle()
        assertEquals(listOf(song(0).id), f.starts)
        assertEquals(id, f.view.session)
        f.queue.next(id)
        settle()
        assertEquals(listOf(song(0).id, song(1).id), f.starts)
    }

    @Test fun failedHandoffCannotLeaveAReceiverAttachedToAnUnconfirmedReplacement() = runBlocking {
        val f = fixture(page(0, 1, binding = local))
        val id = f.start()
        val receiver = f.receiver()
        f.receipt = { f.publish(it); WatchStartResult.NoStatus }
        assertTrue(receiver.execute(id, ReceiverAction.Next))
        settle()
        val unconfirmed = checkNotNull(f.publisher.liveId)
        assertNotEquals(id, unconfirmed)
        assertNull(f.queue.connectLease.value)
        assertNull(receiver.snapshot())
        assertFalse(receiver.execute(unconfirmed, ReceiverAction.Pause))
    }

    @Test fun remoteTransportRequiresThePlayerOwnerAndNeverStartsAudioBySkippingWhilePaused() = runBlocking {
        val f = fixture(page(0, 1, 2, binding = local))
        val id = f.start(1)
        var owner: Long? = id + 1
        var safe = true
        var advancing = true
        val resumes = mutableListOf<Long>()
        val receiver = f.receiver(owner = { owner }, advancing = { advancing }, safeOutput = { safe },
            resume = { resumes += it; f.phase(WatchPhase.PLAYING); true })
        assertNull(receiver.snapshot())
        assertFalse(receiver.execute(id, ReceiverAction.Pause))
        owner = id
        advancing = false
        assertEquals(WatchPhase.WAITING, receiver.snapshot()?.phase)
        assertFalse(receiver.execute(id, ReceiverAction.Next))
        assertFalse(receiver.execute(id, ReceiverAction.Resume))
        advancing = true
        assertEquals(275L, receiver.snapshot()?.positionMs)
        safe = false
        assertFalse(receiver.execute(id, ReceiverAction.Next))
        assertFalse(receiver.execute(id, ReceiverAction.Previous))
        safe = true
        assertTrue(receiver.execute(id, ReceiverAction.Pause))
        assertTrue(receiver.execute(id, ReceiverAction.Pause))
        assertEquals(WatchPhase.PAUSED, f.hub.active.value?.track?.phase)
        assertEquals(0L, receiver.snapshot()?.positionMs)
        assertFalse(receiver.execute(id, ReceiverAction.Next))
        assertFalse(receiver.execute(id, ReceiverAction.Previous))
        owner = null
        assertFalse(receiver.execute(id, ReceiverAction.Resume))
        owner = id
        safe = false
        assertFalse(receiver.execute(id, ReceiverAction.Resume))
        settle()
        assertTrue(resumes.isEmpty())
        assertEquals(listOf(song(1).id), f.starts)
        safe = true
        assertTrue(receiver.execute(id, ReceiverAction.Resume))
        assertTrue(receiver.execute(id, ReceiverAction.Resume))
        assertEquals(listOf(id), resumes)
        assertEquals(WatchPhase.PLAYING, receiver.snapshot()?.phase)
    }

    @Test fun remotePauseCanStillCancelANextThatHasNotDispatched() = runBlocking {
        val f = fixture(page(0, 1, binding = local))
        val id = f.start()
        val receiver = f.receiver()
        assertTrue(receiver.execute(id, ReceiverAction.Next))
        assertTrue(f.view.busy)
        assertTrue(receiver.execute(id, ReceiverAction.Pause))
        settle()
        assertEquals(WatchPhase.PAUSED, receiver.snapshot()?.phase)
        assertFalse(f.view.busy)
        assertEquals(listOf(song(0).id), f.starts)
    }

    @Test fun remoteOptionsAreAbsoluteAndRetriesDoNotInvalidateThePlayOrderOrPlan() = runBlocking {
        val f = fixture(page(0, 1, 2, binding = local))
        val id = f.start()
        val receiver = f.receiver()
        val options = ReceiverAction.Options(shuffle = true, context = true, track = true)
        assertTrue(receiver.execute(id, options))
        settle()
        val before = f.view
        val plan = checkNotNull(f.queue.ahead.value)
        assertTrue(before.shuffle)
        assertEquals(RepeatMode.Track, receiver.snapshot()?.repeat)
        assertTrue(receiver.execute(id, options))
        assertFalse(receiver.execute(id, ReceiverAction.Options(context = false, track = true)))
        settle()
        assertSame(before, f.view)
        assertSame(plan, f.queue.ahead.value)
        assertTrue(receiver.execute(id, ReceiverAction.Options(track = false)))
        assertEquals(RepeatMode.Queue, f.view.repeat)
        assertTrue(receiver.execute(id, ReceiverAction.Options(context = false)))
        assertEquals(RepeatMode.Off, f.view.repeat)
        assertTrue(f.view.shuffle)
        assertEquals(listOf(song(0).id), f.starts)
    }

    @Test fun preparationChecksOnlyTheLivePlanAndRechecksAfterProviderAccess() = runBlocking {
        val f = fixture()
        val id = f.start()
        val before = f.view
        val target = checkNotNull(f.queue.ahead.value)
        assertEquals(id, target.owner)
        assertEquals(before.upcoming.first(), target.item)
        val checked = mutableListOf<String>()
        f.onAccess = { checked += it }
        assertFalse(f.queue.mayPrepare(WatchAhead(id, target.item)))
        assertNull(f.queue.handoff(id, target.item.song.id))
        f.permitted = false
        assertFalse(f.queue.mayPrepare(target))
        f.permitted = true
        assertTrue(f.queue.mayPrepare(target))
        assertEquals(listOf(song(1).id, song(1).id), checked)
        assertSame(before, f.view)
        f.onAccess = { f.queue.cycleRepeat(id) }
        assertFalse(f.queue.mayPrepare(target))
        settle()
        val replacement = checkNotNull(f.queue.ahead.value)
        assertEquals(target.item, replacement.item)
        assertNotSame(target, replacement)
        assertFalse(f.queue.mayPrepare(target))
        assertEquals(listOf(song(0)), f.metadata)
        assertEquals(listOf(song(0).id), f.starts)
    }

    @Test fun pauseAndResumeRenewThePlanButProgressDoesNotAndAccountChangeRetiresIt() = runBlocking {
        val f = fixture()
        val id = f.start()
        val original = checkNotNull(f.queue.ahead.value)
        f.publisher.update(checkNotNull(f.hub.active.value).track.copy(positionMs = 900L))
        assertSame(original, f.queue.ahead.value)
        f.hub.pause(id)
        assertNull(f.queue.ahead.value)
        f.phase(WatchPhase.PLAYING)
        val resumed = checkNotNull(f.queue.ahead.value)
        assertNotSame(original, resumed)
        assertFalse(f.queue.mayPrepare(original))
        assertTrue(f.queue.mayPrepare(resumed))
        f.account++
        assertFalse(f.queue.mayPrepare(resumed))
        f.queue.accountChanged()
        assertNull(f.queue.ahead.value)
        assertNull(f.queue.view.value)
    }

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
        val target = checkNotNull(f.queue.ahead.value)
        val other = f.hub.Publisher(WatchSource.DOCUMENT, { fail("wrong owner stopped") }, {})
        other.update(checkNotNull(f.hub.active.value).track)
        assertNull(f.queue.ahead.value)
        assertFalse(f.queue.mayPrepare(target))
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
        assertNull(f.queue.ahead.value)
        val second = f.start()
        f.receipt = { WatchStartResult.Headphones }
        assertTrue(f.queue.naturalEnd(second))
        settle()
        assertNull(f.queue.ahead.value)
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

    @Test fun latePreviewCannotReplaceANewQueuesPlanEvenForTheSamePlayingSong() = runBlocking {
        val f = fixture(page(0, more = true))
        val late = kotlinx.coroutines.CompletableDeferred<Unit>()
        var pending = false
        f.load = { _, offset, valid ->
            pending = true
            kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) { late.await() }
            assertFalse(valid())
            page(9, offset = offset)
        }
        try {
            f.start()
            assertTrue(pending)
            assertNull(f.queue.ahead.value)
            val seed = checkNotNull(page(0, 2).select(0))
            val pick = SpotifySelection(seed.song, f.account, seed)
            assertEquals(WatchStartResult.Playing, f.queue.play(pick, f.ports) { true })
            settle()
            val fresh = checkNotNull(f.queue.ahead.value)
            assertEquals(song(2), fresh.item.song)
            late.complete(Unit)
            settle()
            assertSame(fresh, f.queue.ahead.value)
            assertTrue(f.queue.mayPrepare(fresh))
        } finally { late.complete(Unit) }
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
        assertTrue(f.view.upcoming.isEmpty())
        val target = checkNotNull(f.queue.ahead.value)
        assertEquals(SEARCH_LIMIT, target.item.slot)
        assertTrue(f.queue.mayPrepare(target))
        assertFalse(f.queue.automatic(old))
        f.receipt = { id ->
            assertSame(target, f.queue.handoff(old, id))
            assertNull(f.queue.handoff(old + 1, id))
            assertNull(f.queue.handoff(old, song(0).id))
            f.publish(id)
            assertNull(f.queue.handoff(old, id))
            WatchStartResult.Playing
        }
        assertTrue(f.queue.naturalEnd(old))
        f.phase(WatchPhase.WAITING)
        assertSame(target, f.queue.ahead.value)
        assertFalse(f.queue.mayPrepare(target))
        assertNull(f.queue.handoff(old, target.item.song.id)) // Not dispatched yet.
        assertTrue(f.queue.automatic(old))
        settle()
        assertFalse(f.queue.automatic(old))
        assertNull(f.queue.ahead.value)
        assertEquals(SEARCH_LIMIT, f.view.current.slot)
        assertEquals(listOf(song(0).id, song(1).id), f.starts)
        assertEquals(1, firstPageReads)
        f.clear()
    }

    @Test fun accountChangeDuringAutomaticDispatchRefusesEvenAnExactHandoff() = runBlocking {
        val f = fixture(page(0, 1, 2, binding = local))
        val id = f.start()
        val target = checkNotNull(f.queue.ahead.value)
        f.receipt = { track ->
            assertSame(target, f.queue.handoff(id, track))
            assertNotNull(f.queue.connectLease.value)
            f.account++
            assertNull(f.queue.handoff(id, track))
            f.queue.accountChanged()
            assertNull(f.queue.connectLease.value)
            WatchStartResult.Changed
        }
        assertTrue(f.queue.naturalEnd(id))
        settle()
        assertNull(f.queue.ahead.value)
        assertNull(f.queue.view.value)
    }

    @Test fun duplicateSongsHaveSeparateOccurrencesAndManualSelectionCannotTakeThePlan() = runBlocking {
        val f = fixture(page(0, 1, 1))
        val id = f.start()
        val target = checkNotNull(f.queue.ahead.value)
        assertEquals(1, target.item.slot)
        f.receipt = { songId ->
            assertEquals(target.item.song.id, songId)
            assertNull(f.queue.handoff(id, songId))
            f.publish(songId)
            WatchStartResult.Playing
        }
        f.queue.select(id, 2)
        assertNull(f.queue.ahead.value)
        assertFalse(f.queue.mayPrepare(target))
        assertTrue(f.queue.naturalEnd(id))
        settle()
        assertEquals(2, f.view.current.slot)
        assertNull(f.queue.ahead.value)
    }

    @Test fun endDuringAnExplicitNextIsNotLabeledAsAutomatic() = runBlocking {
        val f = fixture()
        val id = f.start()
        val target = checkNotNull(f.queue.ahead.value)
        f.receipt = { track ->
            assertNull(f.queue.handoff(id, track))
            f.publish(track)
            WatchStartResult.Playing
        }
        f.queue.next(id)
        assertNull(f.queue.ahead.value)
        assertFalse(f.queue.mayPrepare(target))
        assertTrue(f.queue.naturalEnd(id))
        assertTrue(f.queue.ending(id))
        assertFalse(f.queue.automatic(id))
        settle()
        assertEquals(listOf(song(0).id, song(1).id), f.starts)
    }

    @Test fun queueRepeatCanPlanTheOnlyTrackWithoutShowingItAsAnUpcomingRow() = runBlocking {
        val f = fixture(page(7))
        val id = f.start()
        assertNull(f.queue.ahead.value)
        f.queue.cycleRepeat(id)
        settle()
        val target = checkNotNull(f.queue.ahead.value)
        assertEquals(f.view.current, target.item)
        assertTrue(f.view.upcoming.isEmpty())
        assertFalse(f.view.canNext)
        f.receipt = { track ->
            assertSame(target, f.queue.handoff(id, track))
            f.publish(track)
            WatchStartResult.Playing
        }
        assertTrue(f.queue.naturalEnd(id))
        settle()
        val fresh = checkNotNull(f.queue.ahead.value)
        assertNotEquals(id, fresh.owner)
        assertNotSame(target, fresh)
        assertFalse(f.queue.mayPrepare(target))
        assertTrue(f.queue.mayPrepare(fresh))
    }

    @Test fun shuffleKeepsTheCurrentSlotAndRepeatModesCarryAcrossConfirmedStarts() = runBlocking {
        val f = fixture()
        val last = f.start(2)
        f.queue.toggleShuffle(last)
        settle()
        assertTrue(f.view.shuffle)
        assertEquals(2, f.view.current.slot)
        assertEquals(listOf(0, 1), f.view.upcoming.map { it.slot }.sorted())
        val shuffled = checkNotNull(f.queue.ahead.value)
        assertEquals(f.view.upcoming.first(), shuffled.item)
        f.queue.toggleShuffle(last)
        assertFalse(f.queue.mayPrepare(shuffled))
        f.queue.cycleRepeat(last)
        settle()
        assertFalse(f.view.shuffle)
        assertEquals(RepeatMode.Queue, f.view.repeat)
        assertEquals(0, f.queue.ahead.value?.item?.slot)
        assertEquals(listOf(song(2).id), f.starts)
        assertTrue(f.queue.naturalEnd(last))
        settle()
        assertEquals(0, f.view.current.slot)
        assertEquals(RepeatMode.Queue, f.view.repeat)
        val first = f.view.session
        f.queue.cycleRepeat(first)
        val repeat = checkNotNull(f.queue.ahead.value)
        assertEquals(f.view.current, repeat.item)
        settle()
        assertSame(repeat, f.queue.ahead.value)
        assertEquals(1, f.view.upcoming.first().slot)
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

    @Test fun manualEnqueuePlaysAheadOfCollectionAndThenResumesCollectionOrder() = runBlocking {
        val f = fixture()
        val id = f.start(0)
        val extra = SpotifyLibrarySong("z".repeat(22), "Manual Song", "Guest", true)
        assertTrue(f.queue.enqueue(extra))
        settle()
        assertEquals(extra, f.view.upcoming.first().song)
        assertTrue(f.view.upcoming.first().slot < 0)
        assertEquals(song(1), f.view.upcoming[1].song)

        assertTrue(f.queue.naturalEnd(id))
        settle()
        assertEquals(extra.id, f.view.current.song.id)
        assertEquals(song(1), f.view.upcoming.first().song)

        val manualSession = f.view.session
        assertTrue(f.queue.naturalEnd(manualSession))
        settle()
        assertEquals(song(1).id, f.view.current.song.id)
        assertEquals(listOf(song(0).id, extra.id, song(1).id), f.starts)
    }
}

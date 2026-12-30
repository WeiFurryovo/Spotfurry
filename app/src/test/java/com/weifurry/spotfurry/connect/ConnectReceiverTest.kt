package com.weifurry.spotfurry.connect

import com.weifurry.spotfurry.data.spotify.LibraryBinding
import com.weifurry.spotfurry.data.spotify.LibraryOrigin
import com.weifurry.spotfurry.data.spotify.SpotifyApiException
import com.weifurry.spotfurry.data.spotify.SpotifyLibrarySong
import com.weifurry.spotfurry.data.spotify.SpotifySessionException
import com.weifurry.spotfurry.playback.DeviceCheck
import com.weifurry.spotfurry.playback.WatchPhase
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.*
import org.junit.Test

/** The fake service echoes PUTs as clusters. These tests deliberately need no login or audio. */
class ConnectReceiverTest {
    private val account = LibraryBinding(LibraryOrigin.LOCAL, 7)
    private val reports = mutableListOf<ReceiverReport>()
    private val statuses get() = reports.map { it.status }
    private val changes = MutableStateFlow(0)
    private var current = true
    private var clock = 1000L
    private val state = ReceiverState(11, SpotifyLibrarySong("a".repeat(22), "A", "Test", true),
        WatchPhase.PLAYING, 500, 60_000, canNext = true)
    private var playing: ReceiverState? = state
    private val actions = mutableListOf<ReceiverAction>()
    private var pending: (() -> Boolean)? = null
    private val player = object : ReceiverPlayback {
        override fun snapshot() = playing
        override fun execute(session: Long, action: ReceiverAction, valid: () -> Boolean): Boolean {
            if (!valid() || playing?.session != session) return false
            actions += action
            when (action) {
                ReceiverAction.Pause -> playing = playing?.copy(phase = WatchPhase.PAUSED)
                ReceiverAction.Resume -> playing = playing?.copy(phase = WatchPhase.PLAYING)
                else -> pending = valid
            }
            changes.value++
            return true
        }
    }
    private fun parse(json: String) = ConnectCluster.parse(Json.parseToJsonElement(json).jsonObject)
    private val empty = parse("""{"devices":{}}""")
    private fun other(paused: Boolean = false, restricted: Boolean = false, buffering: Boolean = false) =
        parse("""{"active_device_id":"p","devices":{"p":{"name":"Phone","is_restricted":$restricted,
        "capabilities":{"is_controllable":true}}},"player_state":{"is_playing":true,
        "is_buffering":$buffering,"is_paused":$paused,"track":{"uri":"spotify:track:${"b".repeat(22)}"}}}""")

    private inner class Link : ConnectLink {
        override val events = Channel<ConnectEvent>(16).apply { trySend(ConnectEvent.Hello("conn")) }
        var closed = false
        var live = true
        var device = ""
        var armed: Long? = null
        override var deviceHttpStatus: Int? = 200
        var registered: suspend () -> ConnectCluster? = { empty }
        var response: suspend (JsonObject) -> ConnectCluster? = { echo(it) }
        val puts = mutableListOf<JsonObject>()
        val replies = mutableListOf<Boolean>()
        val pulses = mutableListOf<Boolean>()
        fun echo(body: JsonObject = puts.last()): ConnectCluster {
            val info = body.getValue("device").jsonObject
            return parse("""{"active_device_id":"$device","devices":{"$device":${info["device_info"]}},
                "player_state":${info["player_state"]}}""")
        }
        fun push(cluster: ConnectCluster) = events.trySend(ConnectEvent.Update(cluster)).getOrThrow()
        fun send(action: ReceiverAction?, number: Long = 1L, session: Long? = armed,
                 at: Long = clock, target: String? = device) {
            val req = ReceiverRequest("k$number", "phone", number, action, target)
            events.trySend(ConnectEvent.Command(req, session, at)).getOrThrow()
        }
        override fun connected() = !closed && live
        override fun acceptCommandsFor(session: Long?) { armed = session }
        override fun reply(request: ReceiverRequest, success: Boolean): Boolean { replies += success; return true }
        override fun pulse(reply: Boolean): Boolean { pulses += reply; return true }
        override suspend fun exchange(id: String, request: ConnectRequest, current: () -> Boolean): ConnectCluster? {
            assertTrue(current())
            assertEquals("conn", id)
            assertEquals("PUT", request.method)
            if (device.isEmpty()) device = request.path.substringAfterLast('/')
            assertEquals("/connect-state/v1/devices/$device", request.path)
            val body = request.receiverJson()
            puts += body
            return if (puts.size == 1) registered() else response(body)
        }
        override fun close(id: String?, observer: String) {
            assertFalse(closed)
            assertNull(armed)
            if (device.isNotEmpty()) assertEquals(device, observer)
            closed = true
        }
    }
    // The first response can contain a previous player's state even with no active ID.
    private fun Link.listed(
        player: String = "{}", time: Long = 0, active: String = "", controllable: Boolean = true,
        extra: String = ""
    ): ConnectCluster = parse("""{"server_timestamp_ms":"$time","active_device_id":"$active",
        "devices":{"$device":{"device_id":"$device","capabilities":{"is_controllable":$controllable}}$extra},
        "player_state":$player}""")
    private val previousTrack = """"track":{"uri":"spotify:track:${"z".repeat(22)}"}"""
    private val refreshes = mutableListOf<Boolean>()
    private fun CoroutineScope.start(vararg links: Link, owner: LibraryBinding = account,
                                     backoff: List<Long> = emptyList(), hello: Long = 2000) =
        launch(start = CoroutineStart.UNDISPATCHED) {
            var index = 0
            val transport = ConnectTransport { selected, refresh, valid ->
                assertTrue(valid())
                assertEquals(account, selected)
                refreshes += refresh
                links[index++]
            }
            ConnectReceiver(transport, "Watch", ConnectTiming(helloMs = hello, backoffMs = backoff),
                { clock }, { clock + 123456L }).run(owner, player, changes.map { Unit }, { current }, reports::add)
        }
    private suspend fun settle() { repeat(6) { yield() } }

    @Test fun requiresDesktopAndConfirmedLocalPlaybackBeforeOpening() = runBlocking {
        start(owner = account.copy(origin = LibraryOrigin.WEB)).join()
        playing = state.copy(phase = WatchPhase.PAUSED)
        val link = Link()
        val job = start(link)
        playing = state.copy(phase = WatchPhase.WAITING)
        changes.value++
        settle()
        assertTrue(refreshes.isEmpty())
        playing = state
        changes.value++
        settle()
        assertEquals(ReceiverStatus.ONLINE, statuses.last())
        assertEquals(state.session, link.armed)
        assertEquals(listOf("false", "true"), link.puts.map { it["is_active"].toString() })
        assertFalse("player_state" in link.puts.first().getValue("device").jsonObject)
        assertEquals(state.song.id, link.echo().playback?.id)
        assertNull(link.echo().forObserver().playback)
        assertEquals(DeviceCheck.Unconfirmed, link.echo().forObserver().check)
        job.cancelAndJoin()
        assertTrue(link.closed)
    }

    @Test fun neverCompetesWithAudibleBufferingRestrictedOrAmbiguousDevices() = runBlocking {
        for (cluster in listOf(other(), other(buffering = true), other(paused = true, restricted = true),
            parse("""{"devices":{},"active_device_id":"unknown"}"""),
            parse("""{"devices":{},"player_state":{"is_playing":true}}"""))) {
            val link = Link().apply { registered = { cluster } }
            val job = start(link)
            assertEquals(1, link.puts.size)
            clock += 2001
            changes.value++
            withTimeout(1000) { job.join() }
            assertTrue(link.closed)
            assertEquals(1, link.puts.size)
            assertFalse(statuses.last() == ReceiverStatus.ONLINE)
        }
        val paused = Link().apply { registered = { other(paused = true) } }
        val job = start(paused)
        assertEquals(ReceiverStatus.ONLINE, statuses.last())
        job.cancelAndJoin()
    }

    @Test fun quietHistoryNeedsThisWatchAndNeverSuppliesItsPlaybackEcho() = runBlocking {
        for (flags in listOf(""""is_playing":false""", """"is_paused":true,"is_playing":true""")) {
            val link = Link().apply {
                registered = { listed("""{$previousTrack,$flags}""") }
                response = { null }
            }
            val job = start(link)
            assertEquals(2, link.puts.size)
            assertEquals(state.song.id, link.echo().playback?.id)
            assertNull(link.armed)
            link.send(ReceiverAction.Pause)
            link.push(link.echo())
            settle()
            assertEquals(listOf(false), link.replies)
            assertEquals(state.session, link.armed)
            assertEquals(ReceiverStatus.ONLINE, statuses.last())
            job.cancelAndJoin()
        }
        assertTrue(actions.isEmpty())
    }

    @Test fun quietHistoryCannotGrantControlToMissingRestrictedOrConflictingReceivers() = runBlocking {
        val history = """{$previousTrack,"is_paused":true}"""
        val missing = Link().apply {
            registered = { parse("""{"devices":{"wrong":{"capabilities":{"is_controllable":true}}},
                "player_state":$history}""") }
        }
        val restricted = Link().apply { registered = { listed(history, controllable = false) } }
        val conflict = Link().apply { registered = { listed(history, extra = """, "p":{"is_active":true}""") } }
        val blocked = Link().apply { registered = { listed("""{$previousTrack,"is_paused":true,
            "restrictions":{"disallow_interrupting_playback_reasons":["disallowed"]}}""") } }
        for ((link, expected) in listOf(missing to "R05-200", restricted to "R04-200",
            conflict to "R15-200", blocked to "R23-200")) {
            val job = start(link)
            clock += 2000
            changes.value++
            withTimeout(1000) { job.join() }
            assertEquals(expected, reports.last().code)
            assertEquals(1, link.puts.size)
            assertTrue(link.closed)
        }
        assertFalse(ReceiverStatus.ONLINE in statuses)
    }

    @Test fun incompleteFirst200CanBeResolvedByANewerBufferedFullSnapshot() = runBlocking {
        val link = Link().apply {
            registered = {
                push(listed(time = 101))
                listed(time = 100, active = "missing")
            }
            response = { null }
        }
        val job = start(link)
        assertEquals(2, link.puts.size)
        assertNull(link.armed)
        assertEquals(ReceiverStatus.CONNECTING, statuses.last())
        link.push(parse("""{"timestamp":102, "active_device_id":"${link.device}",
            "devices":{"${link.device}":{"capabilities":{"is_controllable":true}}},
            "player_state":${link.puts.last().getValue("device").jsonObject["player_state"]}}"""))
        settle()
        assertEquals(state.session, link.armed)
        assertEquals(ReceiverStatus.ONLINE, statuses.last())
        job.cancelAndJoin()
    }

    @Test fun uncertainInitial200StaysDisarmedUntilStrictlyNewerCorroboration() = runBlocking {
        val link = Link().apply {
            registered = { listed("""{$previousTrack}""", time = 20) }
            response = { null }
        }
        val job = start(link)
        assertFalse(link.closed)
        assertEquals(ReceiverStatus.CONNECTING, statuses.last())
        link.events.trySend(ConnectEvent.Ping)
        link.send(ReceiverAction.Pause)
        for (time in listOf(0L, 19L, 20L)) link.push(link.listed(time = time))
        changes.value++
        settle()
        assertEquals(listOf(true), link.pulses)
        assertEquals(listOf(false), link.replies)
        assertEquals(1, link.puts.size)
        link.push(parse("""{"timestamp":21,"devices":{}}""")) // Still no registration evidence.
        settle()
        assertEquals(1, link.puts.size)
        link.push(link.listed(time = 22))
        settle()
        assertEquals(2, link.puts.size)
        assertNull(link.armed)
        assertTrue(actions.isEmpty())
        job.cancelAndJoin()
    }

    @Test fun unresolvedAndReappearingOwnershipProblemsCannotInheritAPreviousGrant() = runBlocking {
        val link = Link().apply {
            registered = {
                push(listed("""{$previousTrack,"is_buffering":true}""", time = 102))
                push(listed(time = 102))
                listed(time = 101)
            }
        }
        val job = start(link)
        assertEquals(1, link.puts.size)
        clock += 1900
        link.push(link.listed("""{$previousTrack,"is_buffering":true}""", time = 103))
        settle()
        clock += 100
        changes.value++
        withTimeout(1000) { job.join() }
        assertEquals("R22-200+", reports.last().code)
        assertEquals(1, link.puts.size)
        assertTrue(link.closed)
    }

    @Test fun disappearanceOrRestrictionOfTheJustConfirmedListingCancelsThePendingGrant() = runBlocking {
        for (restricted in listOf(false, true)) {
            val link = Link().apply {
                registered = {
                    push(listed(time = 101))
                    if (restricted) push(listed(time = 102, controllable = false))
                    else push(parse("""{"timestamp":102,"devices":{}}"""))
                    listed(time = 100, active = "missing")
                }
            }
            val job = start(link)
            assertEquals(1, link.puts.size)
            clock += 2000
            changes.value++
            withTimeout(1000) { job.join() }
            assertEquals(if (restricted) ReceiverIssue.PERMISSION else ReceiverIssue.NOT_LISTED, reports.last().issue)
            assertTrue(link.closed)
        }
        assertFalse(ReceiverStatus.ONLINE in statuses)
    }

    @Test fun anotherPlayingDeviceStillWinsWhileSettlingTheFirst200() = runBlocking {
        val link = Link().apply {
            registered = { listed("""{$previousTrack}""") }
        }
        val job = start(link)
        link.push(link.listed(time = 100))
        link.push(other())
        withTimeout(1000) { job.join() }
        assertEquals(1, link.puts.size)
        assertEquals(ReceiverStatus.OTHER_ACTIVE, statuses.last())
        assertTrue(link.closed)
    }

    @Test fun aDifferentLocalSessionCannotInheritAnUnresolvedRegistration() = runBlocking {
        val link = Link().apply { registered = { listed("""{$previousTrack}""", time = 100) } }
        val job = start(link)
        playing = state.copy(session = 12)
        link.push(link.listed(time = 101))
        changes.value++
        withTimeout(1000) { job.join() }
        assertEquals(1, link.puts.size)
        assertEquals(ReceiverIssue.CHANGED, reports.last().issue)
        assertTrue(link.closed)
    }

    @Test fun unresolvedFirst200DiagnosesOnlyTheBlockingSignal() = runBlocking {
        val cases = listOf(
            Link().apply { registered = { parse("""{"devices":{},"active_device_id":null}""") } } to "14",
            Link().apply { registered = { listed(active = "missing") } } to "16",
            Link().apply { registered = { listed(active = "p", extra = """, "p":{"is_offline":true}""") } } to "17",
            Link().apply { registered = { listed("""{$previousTrack}""") } } to "18",
            Link().apply { registered = { listed("""{$previousTrack,"is_playing":true}""") } } to "19",
            Link().apply { registered = { listed(active = device) } } to "20",
            Link().apply { registered = { listed("""{$previousTrack,"is_playing":null}""") } } to "21",
            Link().apply { registered = { listed("""{$previousTrack,"is_paused":true,"is_buffering":true}""") } } to "22"
        )
        for ((link, reason) in cases) {
            val job = start(link)
            assertNull(link.armed)
            clock += 2000
            changes.value++
            withTimeout(1000) { job.join() }
            assertTrue(link.closed)
            assertEquals(1, link.puts.size)
            assertEquals("R$reason-200", reports.last().code)
            assertFalse(reports.last().toString().contains(link.device))
        }
        assertFalse(ReceiverStatus.ONLINE in statuses)
    }

    @Test fun queuedOwnershipChangeDuringRegistrationWinsBeforeAnyActivePut() = runBlocking {
        val link = Link().apply { registered = { push(other()); empty } }
        withTimeout(1000) { start(link).join() }
        assertEquals(1, link.puts.size)
        assertEquals(ReceiverStatus.OTHER_ACTIVE, statuses.last())
    }

    @Test fun ackDrainsAlreadyBufferedSnapshotBeforeFirstActivePut() = runBlocking {
        val link = Link().apply {
            registered = {
                deviceHttpStatus = 204
                send(ReceiverAction.Pause)
                push(empty)
                null
            }
            response = { deviceHttpStatus = 200; echo(it) }
        }
        val job = start(link)
        assertEquals(listOf("false", "true"), link.puts.map { it["is_active"].toString() })
        assertEquals(listOf(false), link.replies)
        assertTrue(actions.isEmpty())
        assertEquals(state.session, link.armed)
        assertEquals(ReceiverStatus.ONLINE, statuses.last())
        assertNull(reports.last().code)
        job.cancelAndJoin()
        assertTrue(link.closed)
    }

    @Test fun delayedSnapshotAndPlaybackEchoAreTwoIndependentGates() = runBlocking {
        val link = Link().apply { registered = { null }; response = { null } }
        val job = start(link)
        assertEquals(ReceiverStatus.CONNECTING, statuses.last())
        assertFalse(link.closed)
        clock += 1600
        playing = state.copy(positionMs = 2100)
        changes.value++
        link.events.trySend(ConnectEvent.Ping)
        link.send(ReceiverAction.Pause)
        settle()
        assertEquals(1, link.puts.size)
        assertEquals(listOf(true), link.pulses)
        assertEquals(listOf(false), link.replies)
        assertNull(link.armed)
        link.push(empty)
        settle()
        assertEquals(2, link.puts.size)
        assertEquals(2100L, link.echo().playback?.positionMs)
        assertNull(link.armed)
        clock += 1600 // This would be past the first deadline; the active PUT has its own window.
        link.send(ReceiverAction.Pause, 2)
        link.push(link.echo())
        settle()
        assertEquals(listOf(false, false), link.replies)
        assertTrue(actions.isEmpty())
        assertEquals(state.session, link.armed)
        assertEquals(ReceiverStatus.ONLINE, statuses.last())
        link.send(ReceiverAction.Pause, 3)
        settle()
        assertEquals(listOf(ReceiverAction.Pause), actions)
        job.cancelAndJoin()
    }

    @Test fun ackWithoutSnapshotCannotActivateOrExtendDeadlineOnPingsOrDirtySignals() = runBlocking {
        for (http in listOf(204, 200)) {
            val link = Link().apply { deviceHttpStatus = http; registered = { null } }
            val job = start(link)
            clock += 1999
            changes.value++
            link.events.trySend(ConnectEvent.Ping)
            settle()
            assertFalse(link.closed)
            assertEquals(1, link.puts.size)
            clock++
            link.push(empty) // A late push is not a grant, even if it wakes the select.
            withTimeout(1000) { job.join() }
            assertTrue(link.closed)
            assertNull(link.armed)
            assertEquals(1, link.puts.size)
            assertEquals(ReceiverStatus.UNCONFIRMED, statuses.last())
            assertEquals("R01-${http}A", reports.last().code)
        }
        assertFalse(ReceiverStatus.ONLINE in statuses)
    }

    @Test fun heartbeatCannotPromoteAnAckToAnActivationGrant() = runBlocking {
        val link = Link().apply { registered = { null } }
        val job = start(link, hello = 45_000)
        clock += 30_000
        changes.value++
        settle()
        assertEquals(listOf(false), link.pulses)
        link.events.trySend(ConnectEvent.Pong)
        settle()
        assertEquals(1, link.puts.size)
        assertNull(link.armed)
        job.cancelAndJoin()
        assertTrue(link.closed)
    }

    @Test fun ackDoesNotOverrideACompetingOrAmbiguousBufferedClaim() = runBlocking {
        val stamped = parse("""{"timestamp":100,"devices":{}}""")
        val ambiguous = parse("""{"active_device_id":"unknown","devices":{}}""")
        for (claim in listOf(other(), ambiguous)) {
            val link = Link().apply { registered = { push(stamped); push(claim); null } }
            withTimeout(1000) { start(link).join() }
            assertEquals(1, link.puts.size)
            assertNull(link.armed)
            if (claim === ambiguous) assertEquals("R03-200A+", reports.last().code)
            else assertEquals(ReceiverStatus.OTHER_ACTIVE, statuses.last())
        }
        val racing = Link().apply { registered = { stamped }; response = { push(other()); null } }
        withTimeout(1000) { start(racing).join() }
        assertEquals(2, racing.puts.size)
        assertEquals(ReceiverStatus.OTHER_ACTIVE, statuses.last())
        assertFalse(ReceiverStatus.ONLINE in statuses)
    }

    @Test fun stoppedOrRevokedWhileWaitingForFirstSnapshotClosesWithoutActivation() = runBlocking {
        val stopped = Link().apply { registered = { null } }
        val waiting = start(stopped)
        playing = null
        changes.value++
        settle()
        assertTrue(stopped.closed)
        assertEquals(1, stopped.puts.size)
        assertEquals(ReceiverStatus.IDLE, statuses.last())
        waiting.cancelAndJoin()
        playing = state
        val revoked = Link().apply { registered = { null } }
        val job = start(revoked)
        current = false
        revoked.push(empty)
        withTimeout(1000) { job.join() }
        assertTrue(revoked.closed)
        assertEquals(1, revoked.puts.size)
        assertFalse(ReceiverStatus.ONLINE in statuses)
    }

    @Test fun httpSuccessAloneDoesNotArmControls() = runBlocking {
        val link = Link().apply { response = { null } }
        val job = start(link)
        assertNull(link.armed)
        link.send(ReceiverAction.Pause)
        settle()
        assertEquals(listOf(false), link.replies)
        assertTrue(actions.isEmpty())
        link.push(link.echo())
        settle()
        assertEquals(ReceiverStatus.ONLINE, statuses.last())
        link.send(ReceiverAction.Pause, 2)
        settle()
        assertEquals(listOf(ReceiverAction.Pause), actions)
        job.cancelAndJoin()
    }

    @Test fun acknowledgementDoesNotReplaceRealStateAndDuplicateSkipsDoNotRunTwice() = runBlocking {
        val link = Link()
        val job = start(link)
        link.send(ReceiverAction.Next)
        link.send(ReceiverAction.Next)
        settle()
        assertEquals(listOf(true, true), link.replies)
        assertEquals(listOf(ReceiverAction.Next), actions)
        assertEquals(state.song.id, link.echo().playback?.id)
        assertTrue(requireNotNull(pending).invoke())
        assertEquals(1L, link.puts.last()["last_command_message_id"].toString().toLong())
        assertEquals("phone", link.puts.last().getValue("last_command_sent_by_device_id").jsonPrimitive.content)
        link.push(other())
        withTimeout(1000) { job.join() }
        assertEquals(ReceiverStatus.OTHER_ACTIVE, statuses.last())
        assertFalse(requireNotNull(pending).invoke())
        assertTrue(link.closed)
        assertEquals(1, refreshes.size)
    }

    @Test fun commandPauseResumeAndLocalQueueMovesAreReportedFromTheActualPlayer() = runBlocking {
        val link = Link()
        val job = start(link)
        link.send(ReceiverAction.Pause)
        settle()
        assertTrue(link.echo().explicitlyPaused)
        link.send(ReceiverAction.Resume, 2)
        settle()
        assertTrue(link.echo().playback!!.isPlaying)
        val before = link.puts.size
        playing = state.copy(positionMs = 1500)
        changes.value++
        settle()
        assertEquals(before, link.puts.size)
        playing = null
        changes.value++
        settle()
        assertNull(link.armed)
        playing = state.copy(session = 12, song = state.song.copy(id = "b".repeat(22)))
        changes.value++
        settle()
        assertEquals(12L, link.armed)
        assertEquals(playing!!.song.id, link.echo().playback?.id)
        assertEquals(1, refreshes.size)
        job.cancelAndJoin()
    }

    @Test fun staleSameUriEchoCannotAuthorizeANewOccurrence() = runBlocking {
        val link = Link()
        val job = start(link)
        val first = link.echo()
        link.response = { first }
        playing = state.copy(session = 12)
        changes.value++
        settle()
        assertNull(link.armed)
        link.send(ReceiverAction.Next, session = 11L)
        link.push(link.echo())
        settle()
        assertEquals(12L, link.armed)
        assertTrue(actions.isEmpty())
        job.cancelAndJoin()
    }

    @Test fun mismatchedExpiredUnsupportedAndBufferedCommandsAreRejected() = runBlocking {
        val link = Link()
        val job = start(link)
        link.send(ReceiverAction.Next, 1, session = 88)
        link.send(ReceiverAction.Next, 2, at = clock - 3001)
        link.send(ReceiverAction.Next, 3, target = "another")
        link.send(null, 4)
        settle()
        // Pause locally before the already queued resume reaches the main dispatcher.
        link.send(ReceiverAction.Resume, 5)
        playing = state.copy(phase = WatchPhase.PAUSED)
        changes.value++
        settle()
        assertEquals(List(5) { false }, link.replies)
        link.live = false
        link.send(ReceiverAction.Resume, 6)
        withTimeout(1000) { job.join() }
        assertTrue(actions.isEmpty())
        assertEquals(ReceiverStatus.FAILED, statuses.last())
    }

    @Test fun heartbeatCorrectsProgressAndDroppedPongRemovesTheDevice() = runBlocking {
        val link = Link()
        val job = start(link)
        clock += 30000
        playing = state.copy(positionMs = 30000)
        link.events.trySend(ConnectEvent.Ping)
        settle()
        assertEquals(listOf(true, false), link.pulses)
        assertEquals(30000L, link.echo().playback?.positionMs)
        clock += 10000
        changes.value++
        withTimeout(1000) { job.join() }
        assertTrue(link.closed)
        assertEquals(ReceiverStatus.FAILED, statuses.last())
    }

    @Test fun noEchoTimesOutWithoutReassertingOrInventingAPlayer() = runBlocking {
        val link = Link().apply { response = { null } }
        val job = start(link)
        clock += 2001
        changes.value++
        withTimeout(1000) { job.join() }
        assertEquals(ReceiverStatus.UNCONFIRMED, statuses.last())
        assertFalse(statuses.contains(ReceiverStatus.ONLINE))
        assertEquals(2, link.puts.size)
    }

    @Test fun pendingFirstEchoCannotReassertOrRenewTheWindowOnLocalChanges() = runBlocking {
        val link = Link().apply { response = { deviceHttpStatus = 204; null } }
        val job = start(link)
        clock += 1500
        playing = state.copy(shuffle = true)
        changes.value++
        settle()
        assertEquals(2, link.puts.size)
        clock += 500
        changes.value++
        withTimeout(1000) { job.join() }
        assertEquals("P07-204A", reports.last().code)
        assertTrue(link.closed)
        val moved = Link().apply { response = { null } }
        val second = start(moved)
        playing = state.copy(session = 12)
        changes.value++
        withTimeout(1000) { second.join() }
        assertEquals(2, moved.puts.size)
        assertEquals(ReceiverIssue.CHANGED, reports.last().issue)
        assertFalse(ReceiverStatus.ONLINE in statuses)
    }

    @Test fun hangingActivationPutIsCancelledOnceWithoutTreatingTimeoutAsAnAck() = runBlocking {
        val link = Link().apply {
            response = { deviceHttpStatus = null; CompletableDeferred<ConnectCluster>().await() }
        }
        withTimeout(2000) { start(link, hello = 150, backoff = listOf(0)).join() }
        assertEquals(2, link.puts.size)
        assertEquals(1, refreshes.size)
        assertEquals("P07", reports.last().code)
        assertNull(link.armed)
        assertTrue(link.closed)
    }

    @Test fun pendingPlaybackEchoExplainsAbsentDeviceTrackAndInstanceWithoutExposingIds() = runBlocking {
        for (expected in listOf(ReceiverIssue.NOT_LISTED, ReceiverIssue.INACTIVE, ReceiverIssue.TRACK,
            ReceiverIssue.INSTANCE, ReceiverIssue.PERMISSION)) {
            val link = Link().apply {
                response = { body ->
                    val playerState = body.getValue("device").jsonObject.getValue("player_state").jsonObject
                    val playerText = when (expected) {
                        ReceiverIssue.TRACK -> playerState.toString().replace(state.song.id, "c".repeat(22))
                        ReceiverIssue.INSTANCE -> playerState.toString().replace(
                            playerState.getValue("playback_id").jsonPrimitive.content, "different-instance")
                        else -> playerState.toString()
                    }
                    when (expected) {
                        ReceiverIssue.NOT_LISTED -> empty
                        ReceiverIssue.INACTIVE -> parse("""{"devices":{"$device":{}}}""")
                        else -> parse("""{"active_device_id":"$device","devices":{"$device":{
                            "capabilities":{"is_controllable":${expected != ReceiverIssue.PERMISSION}}}},
                            "player_state":$playerText}""")
                    }
                }
            }
            val job = start(link)
            assertNull(link.armed)
            clock += 2001
            changes.value++
            withTimeout(1000) { job.join() }
            val report = reports.last()
            assertEquals(ReceiverStatus.UNCONFIRMED, report.status)
            assertEquals(expected, report.issue)
            assertEquals("P${expected.number}-200", report.code)
            assertFalse(report.toString().contains(link.device))
            assertTrue(link.closed)
        }
        assertFalse(ReceiverStatus.ONLINE in statuses)
    }

    @Test fun rejectedFirstPublicationIsNotRetriedOrMistakenForARegistrationFailure() = runBlocking {
        val link = Link().apply { response = { throw UploadRejected(UploadHint.INSTANCE) } }
        start(link, backoff = listOf(0)).join()
        assertEquals("P24-400-I", reports.last().code)
        assertEquals(ReceiverStatus.FAILED, statuses.last())
        assertFalse(ReceiverStatus.ONLINE in statuses)
        assertEquals(2, link.puts.size)
        assertEquals(listOf(false), refreshes)
        assertNull(link.armed)
        assertTrue(link.closed)
    }

    @Test fun laterRejectionsDistinguishStateReceiptAndLocalTrackChanges() = runBlocking {
        for (number in 25..27) {
            playing = state
            val link = Link()
            val job = start(link, backoff = listOf(0))
            assertEquals(state.session, link.armed)
            link.response = { throw UploadRejected(null) }
            when (number) {
                25 -> { playing = state.copy(shuffle = true); changes.value++ }
                26 -> link.send(ReceiverAction.Pause)
                else -> { playing = state.copy(session = 22); changes.value++ }
            }
            withTimeout(1000) { job.join() }
            assertEquals("P$number-400", reports.last().code)
            assertEquals(3, link.puts.size)
            assertNull(link.armed)
            assertTrue(link.closed)
        }
        assertEquals(listOf(ReceiverAction.Pause), actions)
    }

    @Test fun eventChannel400AfterAnAckIsNotAttributedToTheSuccessfulPut() = runBlocking {
        val link = Link().apply { response = { deviceHttpStatus = 204; null } }
        val job = start(link)
        link.events.close(SpotifyApiException(400))
        withTimeout(1000) { job.join() }
        assertEquals("P28-400", reports.last().code)
        assertEquals(2, link.puts.size)
        assertTrue(link.closed)
    }

    @Test fun formatAndSessionErrorsAreScopedToTheFailingStageAndNeverEchoUnknownText() = runBlocking {
        val malformed = Link().apply { registered = { throw SpotifySessionException("DATA") } }
        start(malformed).join()
        assertEquals("R02-200", reports.last().code)
        assertEquals(1, malformed.puts.size)
        val denied = Link().apply { response = { throw SpotifyApiException(403) } }
        start(denied).join()
        assertEquals("P12-403", reports.last().code)
        assertEquals(ReceiverStatus.DENIED, statuses.last())
        val changed = Link().apply { registered = { deviceHttpStatus = null; throw SpotifySessionException("CHANGED") } }
        start(changed).join()
        assertEquals("R10", reports.last().code)
        val unknown = Link().apply { response = { throw SpotifySessionException("do-not-display") } }
        start(unknown).join()
        assertEquals("P12-200", reports.last().code)
        assertFalse(reports.toString().contains("do-not-display"))
    }

    @Test fun revokedAccountAndCancellationDuringPutCannotLeaveControlsOrABackgroundSocket() = runBlocking {
        val link = Link().apply { registered = { current = false; empty } }
        start(link).join()
        assertTrue(link.closed)
        assertEquals(1, link.puts.size)
        current = true
        val hold = Link().apply { response = { CompletableDeferred<ConnectCluster>().await() } }
        val job = start(hold)
        assertEquals(2, hold.puts.size)
        job.cancelAndJoin()
        assertTrue(hold.closed)
        assertNull(hold.armed)
    }

    @Test fun renewsOnceAndDoesNotRetryForbiddenOrLimitedRegistrations() = runBlocking {
        val first = Link().apply { registered = { throw SpotifyApiException(401) } }
        val denied = Link().apply { registered = { throw SpotifyApiException(403) } }
        start(first, denied, backoff = listOf(0)).join()
        assertEquals(listOf(false, true), refreshes)
        assertEquals(ReceiverStatus.DENIED, statuses.last())
        assertNotEquals(first.device, denied.device)
        val limited = Link().apply { registered = { throw SpotifyApiException(429) } }
        start(limited, backoff = listOf(0)).join()
        assertEquals(ReceiverStatus.RATE_LIMITED, statuses.last())
        assertTrue(listOf(first, denied, limited).all { it.closed })
        assertEquals(3, refreshes.size)
    }

    @Test fun brokenLinkReopensWithANewIdAndDoesNotReplayAmbiguousCommands() = runBlocking {
        val first = Link()
        val next = Link()
        val job = start(first, next, backoff = listOf(0))
        first.send(ReceiverAction.Next, target = null)
        settle()
        first.events.close(IOException())
        settle()
        assertTrue(first.closed)
        assertNotEquals(first.device, next.device)
        assertFalse("last_command_sent_by_device_id" in next.puts.last())
        assertFalse("last_command_message_id" in next.puts.last())
        next.send(ReceiverAction.Next, target = null)
        settle()
        assertEquals(listOf(ReceiverAction.Next), actions)
        assertFalse(requireNotNull(pending).invoke())
        job.cancelAndJoin()
    }
}

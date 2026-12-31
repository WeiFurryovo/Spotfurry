package com.weifurry.spotfurry.connect

import com.weifurry.spotfurry.data.spotify.LibraryBinding
import com.weifurry.spotfurry.data.spotify.LibraryOrigin
import com.weifurry.spotfurry.data.spotify.SpotifyApiException
import com.weifurry.spotfurry.data.spotify.SpotifyLibrarySong
import com.weifurry.spotfurry.data.spotify.SpotifySessionException
import com.weifurry.spotfurry.playback.DeviceCheck
import com.weifurry.spotfurry.playback.WatchPhase
import java.io.IOException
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
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.*
import org.junit.Test

/** Verifies Flutify-aligned ConnectStateDevice receiver behavior without network or audio. */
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
        var deactivated = false
        override var deviceHttpStatus: Int? = 200
        var registered: suspend () -> ConnectCluster? = { null }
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
        fun pushActive(activeId: String?) = events.trySend(ConnectEvent.ActiveDevice(activeId)).getOrThrow()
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
            if (ReceiverDevice.matchesInactive(request.path)) {
                assertEquals("/connect-state/v1/devices/$device/inactive?notify=false", request.path)
                deactivated = true
                return null
            }
            if (device.isEmpty()) device = request.path.substringAfterLast('/')
            assertEquals("/connect-state/v1/devices/$device", request.path)
            assertEquals("application/x-protobuf", request.accept)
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

    private val refreshes = mutableListOf<Boolean>()
    private fun CoroutineScope.start(
        vararg links: Link,
        owner: LibraryBinding = account,
        backoff: List<Long> = emptyList(),
        hello: Long = 2000,
        takeoverGraceMs: Long = 8000,
        deviceId: () -> String = LocalReceiverIds::create
    ) = launch(start = CoroutineStart.UNDISPATCHED) {
        var index = 0
        val transport = ConnectTransport { selected, refresh, valid ->
            assertTrue(valid())
            assertEquals(account, selected)
            refreshes += refresh
            links[index++]
        }
        ConnectReceiver(
            transport = transport,
            name = "Watch",
            timing = ConnectTiming(helloMs = hello, backoffMs = backoff, takeoverGraceMs = takeoverGraceMs),
            now = { clock },
            wall = { clock + 123456L },
            deviceId = deviceId
        ).run(owner, player, changes.map { Unit }, { current }, reports::add)
    }

    private suspend fun settle() { repeat(6) { yield() } }

    @Test fun requiresDesktopAndConfirmedLocalPlaybackThenActivatesWithPureProtobuf() = runBlocking {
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
        assertEquals("NEW_DEVICE", link.puts.first()["put_state_reason"]?.jsonPrimitive?.content)
        assertEquals("PLAYER_STATE_CHANGED", link.puts.last()["put_state_reason"]?.jsonPrimitive?.content)
        assertEquals(state.song.id, link.echo().playback?.id)
        assertNull(link.echo().forObserver().playback)
        assertEquals(DeviceCheck.Unconfirmed, link.echo().forObserver().check)
        job.cancelAndJoin()
        assertTrue(link.closed)
    }

    @Test fun activatesImmediatelyDespiteStaleIdleRestrictionsOrFlutifyPausedBufferingOr204Ack() = runBlocking {
        // Previously R23-200 (stale idle restrictions), R22-200 (Flutify paused+buffering), and R01-204A (empty ACK).
        val staleRestrictedIdle = parse("""{"devices":{},"player_state":{"is_paused":true,
            "restrictions":{"disallow_interrupting_playback_reasons":["not_supported"],"disallow_playing_reasons":["not_supported"]}}}""")
        val flutifyPaused = other(paused = true, buffering = true)
        for (initial in listOf(null, empty, staleRestrictedIdle, flutifyPaused)) {
            val link = Link().apply {
                deviceHttpStatus = if (initial == null) 204 else 200
                registered = { initial }
                response = { null } // Even a 204 ACK on active PUT goes ONLINE immediately (Flutify behavior).
            }
            val job = start(link)
            settle()
            assertEquals(ReceiverStatus.ONLINE, statuses.last())
            assertEquals(2, link.puts.size)
            assertEquals(state.session, link.armed)
            assertNull(reports.last().code)
            job.cancelAndJoin()
            assertTrue(link.closed)
        }
    }

    @Test fun takeoverGraceIgnoresStaleOtherDeviceThenDeactivatesAndResumesOnLocalPlay() = runBlocking {
        val first = Link().apply { response = { null } } // Active PUT returns 204, takeoverSeen is still false.
        val second = Link()
        val fixedId = "1234567890".repeat(4)
        val job = start(first, second, deviceId = { fixedId })
        settle()
        assertEquals(ReceiverStatus.ONLINE, statuses.last())
        assertEquals(fixedId, first.device)

        // Within 8s grace window before seeing ourselves active: stale push naming Flutify is ignored!
        clock += 3000
        first.pushActive("flutify-pc")
        settle()
        assertFalse(first.closed)
        assertEquals(ReceiverStatus.ONLINE, statuses.last())
        assertEquals(WatchPhase.PLAYING, playing?.phase)

        // Server confirms watch is active -> takeoverSeen becomes true.
        first.pushActive(fixedId)
        settle()
        assertFalse(first.closed)

        // Now Flutify takes over -> watch pauses, sends /inactive?notify=false, reports OTHER_ACTIVE.
        first.pushActive("flutify-pc")
        settle()
        assertTrue(first.closed)
        assertTrue(first.deactivated)
        assertEquals(ReceiverStatus.OTHER_ACTIVE, statuses.last())
        assertEquals(WatchPhase.PAUSED, playing?.phase)
        assertEquals(listOf(ReceiverAction.Pause), actions)

        // Explicitly resuming playback on the watch reconnects and reactivates with the same device ID.
        playing = state.copy(phase = WatchPhase.PLAYING)
        changes.value++
        settle()
        assertEquals(ReceiverStatus.ONLINE, statuses.last())
        assertEquals(fixedId, second.device)
        assertEquals(2, second.puts.size)
        job.cancelAndJoin()
        assertTrue(second.closed)
    }

    @Test fun takeoverAfterGraceWindowWithoutSelfEchoStillHandsOff() = runBlocking {
        val link = Link().apply { response = { null } }
        val job = start(link, takeoverGraceMs = 5000)
        settle()
        assertEquals(ReceiverStatus.ONLINE, statuses.last())
        clock += 5000
        link.pushActive("other-device")
        settle()
        assertTrue(link.closed)
        assertTrue(link.deactivated)
        assertEquals(ReceiverStatus.OTHER_ACTIVE, statuses.last())
        assertEquals(WatchPhase.PAUSED, playing?.phase)
        job.cancelAndJoin()
    }

    @Test fun acknowledgementDoesNotDoubleRunDuplicateSkipsAndSendsCommandReceipt() = runBlocking {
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

        // Another device takes over after we were already confirmed active.
        link.push(other())
        settle()
        assertEquals(ReceiverStatus.OTHER_ACTIVE, statuses.last())
        assertTrue(link.closed)
        assertTrue(link.deactivated)
        assertEquals(1, refreshes.size)
        job.cancelAndJoin()
    }

    @Test fun commandPauseResumeSeekAndLocalQueueMovesAreReportedFromActualPlayer() = runBlocking {
        val link = Link()
        val job = start(link)
        link.send(ReceiverAction.Pause)
        settle()
        assertTrue(link.echo().explicitlyPaused)
        link.send(ReceiverAction.Resume, 2)
        settle()
        assertTrue(link.echo().playback!!.isPlaying)

        // Minor position advance within seek tolerance (2s) does not spam PUTs.
        val before = link.puts.size
        clock += 900
        playing = state.copy(positionMs = 1500)
        changes.value++
        settle()
        assertEquals(before, link.puts.size)

        // Explicit seek (> 2s jump) triggers an immediate state update.
        playing = state.copy(positionMs = 20_000)
        changes.value++
        settle()
        assertEquals(before + 1, link.puts.size)
        assertEquals(20_000L, link.echo().playback?.positionMs)

        // Brief handoff gap disarms controls without closing socket; next track re-arms and publishes.
        playing = null
        changes.value++
        settle()
        assertNull(link.armed)
        assertFalse(link.closed)
        playing = state.copy(session = 12, song = state.song.copy(id = "b".repeat(22)))
        changes.value++
        settle()
        assertEquals(12L, link.armed)
        assertEquals(playing!!.song.id, link.echo().playback?.id)
        assertEquals(1, refreshes.size)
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
        // Pause locally before an already queued resume reaches the main dispatcher.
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

    @Test fun rejectedFirstAndSubsequentPublicationsSurfaceFixedUploadDiagnostics() = runBlocking {
        val rejectedFirst = Link().apply { response = { throw UploadRejected(UploadHint.INSTANCE) } }
        start(rejectedFirst, backoff = listOf(0)).join()
        assertEquals("P24-400-I", reports.last().code)
        assertEquals(ReceiverStatus.FAILED, statuses.last())
        assertFalse(ReceiverStatus.ONLINE in statuses)
        assertEquals(2, rejectedFirst.puts.size)
        assertTrue(rejectedFirst.closed)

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

    @Test fun renewsOnceOn401AndDoesNotRetryForbiddenOrRateLimited() = runBlocking {
        val first = Link().apply { registered = { throw SpotifyApiException(401) } }
        val denied = Link().apply { registered = { throw SpotifyApiException(403) } }
        start(first, denied, backoff = listOf(0)).join()
        assertEquals(listOf(false, true), refreshes)
        assertEquals(ReceiverStatus.DENIED, statuses.last())

        val limited = Link().apply { registered = { throw SpotifyApiException(429) } }
        start(limited, backoff = listOf(0)).join()
        assertEquals(ReceiverStatus.RATE_LIMITED, statuses.last())
        assertTrue(listOf(first, denied, limited).all { it.closed })
    }

    @Test fun brokenLinkReconnectsWithBackoffAndDoesNotReplayOldCommandReceipts() = runBlocking {
        val first = Link()
        val next = Link()
        val job = start(first, next, backoff = listOf(0))
        first.send(ReceiverAction.Next, target = null)
        settle()
        first.events.close(IOException())
        settle()
        assertTrue(first.closed)
        assertEquals(JsonNull, next.puts.last()["last_command_sent_by_device_id"])
        assertEquals(JsonNull, next.puts.last()["last_command_message_id"])
        next.send(ReceiverAction.Next, target = null)
        settle()
        assertEquals(listOf(ReceiverAction.Next), actions)
        assertFalse(requireNotNull(pending).invoke())
        job.cancelAndJoin()
        assertTrue(next.closed)
    }
}

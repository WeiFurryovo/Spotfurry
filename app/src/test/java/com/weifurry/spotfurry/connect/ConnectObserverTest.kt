package com.weifurry.spotfurry.connect

import com.weifurry.spotfurry.data.spotify.LibraryBinding
import com.weifurry.spotfurry.data.spotify.LibraryOrigin
import com.weifurry.spotfurry.data.spotify.SpotifyApiException
import com.weifurry.spotfurry.data.spotify.SpotifySessionException
import com.weifurry.spotfurry.playback.DeviceCheck
import com.weifurry.spotfurry.playback.RemoteDevice
import com.weifurry.spotfurry.presentation.model.RepeatMode
import com.weifurry.spotfurry.presentation.player.RemoteCommand
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Test

class ConnectObserverTest {
    private val local = LibraryBinding(LibraryOrigin.LOCAL, 4)
    private val uri = "spotify:track:" + "b".repeat(22)
    private fun cluster(time: Long = 10, device: String = "a", restrictions: String = "{}", extra: String = "") =
        ConnectCluster.parse(Json.parseToJsonElement("""{
          "server_timestamp_ms":$time,"active_device_id":"$device",
          "devices":{"$device":{"name":"Speaker","capabilities":{"is_controllable":true,"volume_steps":10},
            "volume":1234$extra}},"player_state":{"track":{"uri":"$uri"},"restrictions":$restrictions,
            "is_playing":true,"next_tracks":[{"uri":"$uri"}]}}
        """).jsonObject)

    private inner class Link(hello: Boolean = true) : ConnectLink {
        override val events = Channel<ConnectEvent>(16)
        val pulses = mutableListOf<Boolean>()
        val calls = mutableListOf<ConnectRequest>()
        var register: suspend () -> ConnectCluster = { cluster() }
        var send: suspend () -> Unit = {}
        var closed = false
        var cleanup: String? = null
        init { if (hello) events.trySend(ConnectEvent.Hello("hello")) }
        fun push(value: ConnectCluster) { events.trySend(ConnectEvent.Update(value)).getOrThrow() }
        override fun pulse(reply: Boolean): Boolean { pulses += reply; return true }
        override suspend fun exchange(id: String, request: ConnectRequest, current: () -> Boolean): ConnectCluster? {
            assertEquals("hello", id)
            assertTrue(current())
            calls += request
            if (calls.size == 1) return register()
            send()
            return null
        }
        override fun close(id: String?, observer: String) {
            assertFalse(closed)
            closed = true
            if (id != null) cleanup = ConnectRequests.unregister(observer).path
        }
    }

    private val views = mutableListOf<ConnectView>()
    private val refreshes = mutableListOf<Boolean>()
    private val fast = ConnectTiming(backoffMs = emptyList())
    private fun observer(vararg links: Link, timing: ConnectTiming = fast, now: () -> Long = ::connectClockMs) =
        ConnectObserver(ConnectTransport { owner, refresh, current ->
            assertEquals(local, owner)
            assertTrue(current())
            refreshes += refresh
            links[refreshes.lastIndex]
        }, timing, now)

    @Test fun bufferedPushWinsOverOlderRegistrationAndOlderPushCannotRewind() = runBlocking {
        val socket = Link()
        socket.register = { socket.push(cluster(20, "new")); cluster() }
        val client = observer(socket)
        val job = launch(start = CoroutineStart.UNDISPATCHED) { client.observe(local, { true }, views::add) }
        assertEquals(listOf("new"), views.mapNotNull { it.target?.id })
        socket.push(cluster(19, "old"))
        yield()
        assertEquals("new", views.last().target?.id)
        assertEquals(1, views.last().cluster!!.upcoming.size)
        job.cancelAndJoin()
        assertTrue(socket.closed)
        assertEquals(socket.calls.single().path, socket.cleanup)
        assertEquals(DeviceCheck.Unconfirmed, client.device(local))
    }

    @Test fun cancellingDuringRegistrationDisposesEvenWithoutAnInitialSnapshot() = runBlocking {
        val socket = Link()
        socket.register = { CompletableDeferred<ConnectCluster>().await() }
        val client = observer(socket)
        val job = launch(start = CoroutineStart.UNDISPATCHED) { client.observe(local, { true }, views::add) }
        job.cancelAndJoin()
        assertTrue(views.none { it.cluster != null })
        assertTrue(socket.closed)
        assertEquals(socket.calls.single().path, socket.cleanup)
        assertEquals(1, refreshes.size)
    }

    @Test fun accountChangeDuringRegistrationDoesNotPublishLateData() = runBlocking {
        var active = true
        val socket = Link()
        socket.register = { active = false; cluster() }
        observer(socket).observe(local, { active }, views::add)
        assertTrue(views.none { it.cluster != null })
        assertTrue(socket.closed)
    }

    @Test fun noHelloTimesOutWithoutRegistrationOrCleanupRequest() = runBlocking {
        val socket = Link(false)
        withTimeout(3000) {
            observer(socket, timing = fastTiming(hello = 15)).observe(local, { true }, views::add)
        }
        assertTrue(socket.closed)
        assertTrue(socket.calls.isEmpty())
        assertNull(socket.cleanup)
        assertTrue(views.last().check is DeviceCheck.Failed)
    }

    private fun fastTiming(hello: Long = 1000) = ConnectTiming(helloMs = hello, backoffMs = emptyList())

    @Test fun heartbeatRespondsAndPongTimeoutRevokesTheDevice() = runBlocking {
        var now = 0L
        val socket = Link()
        socket.events.trySend(ConnectEvent.Ping)
        val client = observer(socket, now = { now })
        val job = launch(start = CoroutineStart.UNDISPATCHED) { client.observe(local, { true }, views::add) }
        assertEquals(listOf(true), socket.pulses)
        now = 30_000
        socket.push(cluster(11))
        yield()
        assertEquals(listOf(true, false), socket.pulses)
        now = 31_000
        socket.events.trySend(ConnectEvent.Pong)
        yield()
        now = 61_000
        socket.push(cluster(12))
        yield()
        assertEquals(listOf(true, false, false), socket.pulses)
        now = 72_000
        socket.push(cluster(13))
        withTimeout(3000) { job.join() }
        assertTrue(socket.closed)
        assertTrue(views.last().check is DeviceCheck.Failed)
        assertEquals(DeviceCheck.Unconfirmed, client.device(local))
    }

    @Test fun onlyHandshakeGetsOneAuthRenewalAndNeverFallsBackToWeb() = runBlocking {
        val first = Link().apply { register = { throw SpotifyApiException(401) } }
        val second = Link().apply { register = { throw SpotifyApiException(401) } }
        observer(first, second).observe(local, { true }, views::add)
        assertEquals(listOf(false, true), refreshes)
        assertTrue(first.closed && second.closed)
        assertTrue(views.last().check is DeviceCheck.Failed)
    }

    @Test fun rateLimitsAndForbiddenDoNotStartReconnectLoops() = runBlocking {
        for (status in listOf(403, 429)) {
            refreshes.clear()
            val link = Link().apply { register = { throw SpotifyApiException(status) } }
            observer(link, timing = ConnectTiming(backoffMs = listOf(0))).observe(local, { true }, views::add)
            assertEquals(listOf(false), refreshes)
            assertTrue(views.last().check is DeviceCheck.Failed)
            assertTrue(link.closed)
        }
    }

    @Test fun reconnectBoundAndObserverIdentityPerAttempt() = runBlocking {
        val links = Array(3) { Link().apply { register = { throw IOException() } } }
        observer(*links, timing = ConnectTiming(backoffMs = listOf(0, 0))).observe(local, { true }, views::add)
        assertEquals(3, refreshes.size)
        assertEquals(3, links.map { it.calls.single().path }.distinct().size)
        assertTrue(links.all { it.closed })
        assertTrue(views.last().check is DeviceCheck.Failed)
    }

    @Test fun commandsRespectIdentityRestrictionsAndAccountAndNeverSynthesizePlayback() = runBlocking {
        val link = Link()
        val client = observer(link)
        val job = launch(start = CoroutineStart.UNDISPATCHED) { client.observe(local, { true }, views::add) }
        val initial = views.last()
        val target = initial.target!!
        assertTrue(client.command(local, target, RemoteCommand.Play(false)) { true }.isSuccess)
        assertSame(initial, views.last())
        assertTrue(initial.cluster!!.playback!!.isPlaying)
        assertTrue(client.play(local, target, uri) { true }.isSuccess)
        assertTrue(client.command(local.copy(origin = LibraryOrigin.WEB), target, RemoteCommand.Next) { true }.isFailure)
        assertTrue(client.command(local, RemoteDevice("a", "Speaker"), RemoteCommand.Next) { true }.isFailure)
        assertTrue(client.command(local, target, RemoteCommand.Next) { false }.isFailure)
        link.push(cluster(11, restrictions = """{"disallow_playing_reasons":["x"],"disallow_skipping_next_reasons":["x"]}"""))
        yield()
        assertSame(target, views.last().target)
        assertEquals(DeviceCheck.Restricted, client.device(local))
        assertTrue(client.play(local, target, uri) { true }.isFailure)
        assertTrue(client.command(local, target, RemoteCommand.Next) { true }.isFailure)
        assertTrue(client.command(local, target, RemoteCommand.Volume(42)) { true }.isSuccess)
        assertEquals(4, link.calls.size)
        job.cancelAndJoin()
    }

    @Test fun retiredHandleCannotAddressReappearingSpeakerOrCompletePendingSend() = runBlocking {
        val link = Link()
        val client = observer(link)
        val job = launch(start = CoroutineStart.UNDISPATCHED) { client.observe(local, { true }, views::add) }
        val old = views.last().target!!
        val release = CompletableDeferred<Unit>()
        link.send = { release.await() }
        val pending = async(start = CoroutineStart.UNDISPATCHED) { client.command(local, old, RemoteCommand.Next) { true } }
        link.push(cluster(11, "b"))
        link.push(cluster(12, "a"))
        yield()
        release.complete(Unit)
        assertTrue(pending.await().isFailure)
        assertNotSame(old, views.last().target)
        assertTrue(client.command(local, old, RemoteCommand.Next) { true }.isFailure)
        assertEquals(2, link.calls.size)
        job.cancelAndJoin()
    }

    @Test fun noCommandReplayAfterAmbiguousDisconnectOrAuthFailure() = runBlocking {
        val first = Link()
        val next = Link()
        val client = observer(first, next, timing = ConnectTiming(backoffMs = listOf(0)))
        val job = launch(start = CoroutineStart.UNDISPATCHED) { client.observe(local, { true }, views::add) }
        val old = views.last().target!!
        first.send = { throw IOException() }
        assertTrue(client.command(local, old, RemoteCommand.Next) { true }.isFailure)
        first.events.close(IOException())
        yield()
        assertNotSame(old, views.last().target)
        assertTrue(client.command(local, old, RemoteCommand.Next) { true }.isFailure)
        assertEquals(2, first.calls.size)
        assertEquals(1, next.calls.size)
        next.send = { throw SpotifyApiException(401) }
        assertTrue(client.command(local, views.last().target!!, RemoteCommand.Repeat(RepeatMode.Queue)) { true }.isFailure)
        assertEquals(2, next.calls.size)
        val body = requireNotNull(ConnectRequests.register("hobs_" + "e".repeat(40)).wireBody())
        assertTrue(body.isOneShot())
        assertEquals("application/json", body.contentType().toString())
        job.cancelAndJoin()
    }

    @Test fun offlineDevicesAreNotAdvertisedAsOnlineOrControllable() {
        val state = cluster(extra = """, "is_offline":true""")
        assertTrue(state.devices.isEmpty())
        assertNull(state.playback)
        assertFalse(state.allowsPlay)
    }

    @Test fun onlyEmptyReceiverSuccessCanSubstituteAnAckForACluster() {
        fun read(code: Int, body: ByteArray, receiver: Boolean = true) = Response.Builder()
            .request(Request.Builder().url("https://example.invalid/").build())
            .protocol(Protocol.HTTP_1_1).code(code).message("Test").body(body.toResponseBody()).build()
            .use { readRegistration(it, allowEmpty = receiver) }
        assertNull(read(204, byteArrayOf()))
        for (text in listOf("", " \n\t\r ")) {
            assertNull(read(200, text.encodeToByteArray()))
            assertThrows(SpotifySessionException::class.java) { read(200, text.encodeToByteArray(), receiver = false) }
        }
        assertThrows(SpotifyApiException::class.java) { read(403, byteArrayOf()) }
        for (body in listOf("{}", "null", "\u00a0", "{", """{"devices":null}""", " ".repeat(1_048_577))
            .map { it.encodeToByteArray() } + listOf(byteArrayOf(0xc0.toByte(), 0x80.toByte()))) {
            val error = assertThrows(SpotifySessionException::class.java) { read(200, body) }
            assertEquals("DATA", error.reason)
        }
        assertEquals(DeviceCheck.Inactive, read(200, """{"devices":{}}""".encodeToByteArray())?.check)
    }

    @Test fun registrationAcceptsRawJsonWithoutMimeAndLimitsNestingAndBytes() {
        fun response(text: String) = Response.Builder().request(Request.Builder().url("https://example.invalid/").build())
            .protocol(Protocol.HTTP_1_1).code(200).message("OK").body(text.toResponseBody()).build()
        response("""{"devices":{}}""").use { assertEquals(DeviceCheck.Inactive, readRegistration(it)?.check) }
        for (text in listOf("x".repeat(1_048_577), "[".repeat(1000), """{"error":"private"}""")) {
            val failure = assertThrows(SpotifySessionException::class.java) { response(text).use { readRegistration(it) } }
            assertEquals("DATA", failure.reason)
        }
    }
}

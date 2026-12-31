package com.weifurry.spotfurry.connect

import com.weifurry.spotfurry.data.spotify.LibraryBinding
import com.weifurry.spotfurry.data.spotify.LibraryOrigin
import com.weifurry.spotfurry.data.spotify.SpotifyApiException
import com.weifurry.spotfurry.data.spotify.SpotifyPlaybackSnapshot
import com.weifurry.spotfurry.data.spotify.SpotifySessionException
import com.weifurry.spotfurry.data.spotify.spotifyHint
import com.weifurry.spotfurry.playback.DeviceCheck
import com.weifurry.spotfurry.playback.RemoteDevice
import com.weifurry.spotfurry.presentation.model.RepeatMode
import com.weifurry.spotfurry.presentation.player.RemoteCommand
import java.io.IOException
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withTimeoutOrNull

internal fun interface ConnectTransport {
    suspend fun open(owner: LibraryBinding, refresh: Boolean, current: () -> Boolean): ConnectLink
}

internal sealed interface ConnectEvent {
    class Hello(val id: String) : ConnectEvent
    class Update(val cluster: ConnectCluster) : ConnectEvent
    class ActiveDevice(val activeDeviceId: String?) : ConnectEvent
    class Command(val request: ReceiverRequest, val session: Long?, val receivedAt: Long) : ConnectEvent
    data object Ping : ConnectEvent
    data object Pong : ConnectEvent
}

internal interface ConnectLink {
    val events: ReceiveChannel<ConnectEvent>
    // Numeric status of the serialized device PUT only. Never use it as a playback receipt.
    val deviceHttpStatus: Int? get() = null
    fun pulse(reply: Boolean): Boolean
    // Only the playback service arms a receiver. Observers never accept inbound controls.
    fun connected(): Boolean = true
    fun acceptCommandsFor(session: Long?) = Unit
    fun reply(request: ReceiverRequest, success: Boolean): Boolean = false
    suspend fun exchange(id: String, request: ConnectRequest, current: () -> Boolean): ConnectCluster?
    fun close(id: String?, observer: String)
}

internal class ConnectView(
    val owner: LibraryBinding,
    val status: String,
    val cluster: ConnectCluster? = null,
    val receivedAt: Long = 0,
    val target: RemoteDevice? = null,
    failed: Boolean = false
) {
    // The chooser can have a stricter policy than pause/resume on an existing song.
    val check: DeviceCheck = when {
        failed -> DeviceCheck.Failed(status)
        cluster == null -> DeviceCheck.Checking
        target == null -> cluster.check
        !cluster.allowsPlay -> DeviceCheck.Restricted
        else -> DeviceCheck.Active(target)
    }

    fun playbackAt(now: Long): SpotifyPlaybackSnapshot? =
        cluster?.playbackAt(now - receivedAt)?.copy(target = target)
}

internal fun connectClockMs() = System.nanoTime() / 1_000_000L

internal class ConnectTiming(
    val helloMs: Long = 10_000, val pingMs: Long = 30_000, val pongMs: Long = 10_000,
    val backoffMs: List<Long> = listOf(1_000, 2_000, 4_000),
    val takeoverGraceMs: Long = 8_000,
    val seekToleranceMs: Long = 2_000
)

/** One foreground use only. All state transitions and dispatch guards run on the caller's UI thread.
 * A reconnect creates a new observer and target identity, even if the same speaker returns. */
internal class ConnectObserver(
    private val transport: ConnectTransport,
    private val timing: ConnectTiming = ConnectTiming(),
    private val now: () -> Long = ::connectClockMs
) {
    private class Live(
        val link: ConnectLink, val observer: String, val id: String, val current: () -> Boolean,
        var view: ConnectView
    )
    private var run: Any? = null
    private var live: Live? = null

    suspend fun observe(owner: LibraryBinding, current: () -> Boolean, publish: (ConnectView) -> Unit) {
        require(owner.origin == LibraryOrigin.LOCAL)
        val context = currentCoroutineContext()
        val token = Any()
        run = token
        fun wanted() = run === token && context.isActive && current()
        var retries = 0
        var renewed = false
        var refresh = false
        try {
            while (wanted()) {
                publish(ConnectView(owner, if (retries == 0 && !renewed) "正在连接 Spotify" else "正在重新连接"))
                try {
                    val link = transport.open(owner, refresh, ::wanted)
                    refresh = false
                    listen(link, owner, ::wanted, publish)
                    return
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    if (!wanted()) return
                    val code = (error as? SpotifyApiException)?.statusCode
                    if (code == 401 && !renewed) {
                        renewed = true
                        refresh = true // Only repeat the observer handshake, never the user's command.
                        continue
                    }
                    val retryable = error is IOException || error is kotlinx.coroutines.channels.ClosedReceiveChannelException ||
                        (code != null && code in 500..599)
                    if (!retryable || retries >= timing.backoffMs.size) {
                        val hint = if (code == 401) "请检查本机账号授权" else error.spotifyHint()
                        publish(ConnectView(owner, hint, failed = true))
                        return
                    }
                    publish(ConnectView(owner, "连接中断，稍后重连"))
                    delay(timing.backoffMs[retries++])
                }
            }
        } finally {
            if (run === token) run = null
        }
    }

    private suspend fun listen(
        link: ConnectLink, owner: LibraryBinding, current: () -> Boolean, publish: (ConnectView) -> Unit
    ) {
        val observer = "hobs_" + (UUID.randomUUID().toString() + UUID.randomUUID()).replace("-", "").take(40)
        var connectionId: String? = null
        try {
            if (!current()) return
            val hello = withTimeoutOrNull(timing.helloMs) {
                var id: String? = null
                while (id == null && current()) {
                    when (val event = link.events.receive()) {
                        is ConnectEvent.Hello -> id = event.id
                        ConnectEvent.Ping -> if (!link.pulse(true)) throw IOException()
                        else -> Unit
                    }
                }
                id
            } ?: throw IOException()
            if (!current()) return
            connectionId = hello
            val initial = link.exchange(hello, ConnectRequests.register(observer), current) ?: throw IOException()
            if (!current()) return
            fun updated(raw: ConnectCluster, previous: ConnectView?): ConnectView {
                val cluster = raw.forObserver()
                val device = (cluster.check as? DeviceCheck.Active)?.device
                val target = previous?.target?.takeIf { it.id == device?.id && it.name == device.name } ?: device
                return ConnectView(owner, "本机账号 · 已连接", cluster, now(), target)
            }
            val session = Live(link, observer, hello, current, updated(initial, null))
            // Pushes can arrive while the PUT is in flight. Drain already queued events before
            // exposing any controls, then use server timestamps, not callback completion order.
            var dirty = true
            var pingAt = now() + timing.pingMs
            var awaitingPong = false
            while (current()) {
                currentCoroutineContext().ensureActive()
                val remaining = pingAt - now()
                if (remaining <= 0) {
                    if (awaitingPong || !link.pulse(false)) throw IOException()
                    awaitingPong = true
                    pingAt = now() + timing.pongMs
                    continue
                }
                val buffered = link.events.tryReceive()
                if (buffered.isClosed) throw buffered.exceptionOrNull() ?: IOException()
                val event = buffered.getOrNull() ?: run {
                    if (dirty) {
                        live = session
                        publish(session.view)
                        dirty = false
                    }
                    withTimeoutOrNull(remaining) { link.events.receive() }
                } ?: continue
                if (!current()) return
                when (event) {
                    is ConnectEvent.Command, is ConnectEvent.ActiveDevice -> Unit // Hidden observers use JSON clusters only.
                    is ConnectEvent.Hello -> throw IOException() // Never rebind controls to a replaced connection.
                    ConnectEvent.Ping -> if (!link.pulse(true)) throw IOException()
                    ConnectEvent.Pong -> if (awaitingPong) {
                        awaitingPong = false
                        // pingAt still holds the pong deadline. Measure the interval from the send,
                        // not the arrival of a usually much earlier pong.
                        pingAt += (timing.pingMs - timing.pongMs).coerceAtLeast(1)
                    }
                    is ConnectEvent.Update -> {
                        val previous = session.view.cluster ?: continue
                        if (event.cluster.timestampMs < previous.timestampMs) continue
                        session.view = updated(event.cluster, session.view)
                        dirty = true
                    }
                }
            }
        } finally {
            if (live?.link === link) live = null
            link.close(connectionId, observer)
        }
    }

    fun device(owner: LibraryBinding): DeviceCheck = live?.takeIf { it.view.owner == owner && it.current() }
        ?.view?.check ?: DeviceCheck.Unconfirmed

    suspend fun play(owner: LibraryBinding, target: RemoteDevice, uri: String, current: () -> Boolean) =
        dispatch(owner, target, current, { it.allowsPlay }) { ConnectRequests.play(it, target.id, uri) }

    suspend fun command(owner: LibraryBinding, target: RemoteDevice, action: RemoteCommand, current: () -> Boolean) =
        dispatch(owner, target, current, { it.permits(action) }) { ConnectRequests.command(it, target.id, action) }

    private suspend fun dispatch(
        owner: LibraryBinding, target: RemoteDevice, current: () -> Boolean,
        permits: (ConnectCluster) -> Boolean, encode: (String) -> ConnectRequest
    ): Result<Unit> {
        fun changed() = Result.failure<Unit>(SpotifySessionException("DEVICE_CHANGED"))
        val session = live ?: return changed()
        fun valid() = live === session && session.current() && current() && session.view.owner == owner &&
            session.view.target === target && session.view.cluster?.let(permits) == true
        currentCoroutineContext().ensureActive()
        if (!valid()) return changed()
        return try {
            session.link.exchange(session.id, encode(session.observer), ::valid)
            currentCoroutineContext().ensureActive()
            // The command can itself change playback restrictions, but not its destination.
            if (live === session && session.current() && current() && session.view.target === target) Result.success(Unit)
            else changed()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            if (!valid()) changed() else Result.failure(e)
        }
    }
}

private fun ConnectCluster.permits(action: RemoteCommand): Boolean {
    val state = playback ?: return false
    if (state.restricted || state.target == null) return false
    val blocked = state.disallowed
    return when (action) {
        is RemoteCommand.Play -> (if (action.enabled) "resuming" else "pausing") !in blocked
        RemoteCommand.Previous -> "skipping_prev" !in blocked
        RemoteCommand.Next -> "skipping_next" !in blocked
        is RemoteCommand.Volume -> state.volumePercent != null && action.value in 0..100
        is RemoteCommand.Shuffle -> "toggling_shuffle" !in blocked
        is RemoteCommand.Repeat -> when (action.value) {
            RepeatMode.Queue -> "toggling_repeat_context" !in blocked
            RepeatMode.Track -> "toggling_repeat_track" !in blocked
            RepeatMode.Off -> "toggling_repeat_context" !in blocked && "toggling_repeat_track" !in blocked
        }
    }
}

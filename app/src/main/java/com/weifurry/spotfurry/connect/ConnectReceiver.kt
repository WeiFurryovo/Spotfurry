package com.weifurry.spotfurry.connect

import com.weifurry.spotfurry.data.spotify.LibraryBinding
import com.weifurry.spotfurry.data.spotify.LibraryOrigin
import com.weifurry.spotfurry.data.spotify.SpotifyApiException
import com.weifurry.spotfurry.data.spotify.SpotifySessionException
import com.weifurry.spotfurry.playback.DeviceCheck
import com.weifurry.spotfurry.playback.WatchPhase
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ClosedReceiveChannelException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withTimeoutOrNull

/** One opt-in Desktop queue. The server must echo the active device and track before commands
 * can reach the existing player. This never issues play/transfer to itself or to another device. */
internal class ConnectReceiver(
    private val transport: ConnectTransport,
    private val name: String,
    private val timing: ConnectTiming = ConnectTiming(),
    private val now: () -> Long = ::connectClockMs,
    private val wall: () -> Long = System::currentTimeMillis
) {
    suspend fun run(
        owner: LibraryBinding, playback: ReceiverPlayback, changes: Flow<Unit>,
        current: () -> Boolean, status: (ReceiverStatus) -> Unit
    ) = coroutineScope {
        if (owner.origin != LibraryOrigin.LOCAL || !current()) return@coroutineScope
        val dirty = Channel<Unit>(Channel.CONFLATED)
        val collect = launch(start = CoroutineStart.UNDISPATCHED) { changes.collect { dirty.trySend(Unit) } }
        val commands = ReceiverCommands()
        fun valid() = isActive && current()
        var retries = 0
        var refresh = false
        var renewed = false
        try {
            while (valid()) {
                if (playback.snapshot()?.phase != WatchPhase.PLAYING) {
                    status(ReceiverStatus.IDLE)
                    dirty.receive()
                    continue
                }
                status(ReceiverStatus.CONNECTING)
                try {
                    val device = ReceiverDevice(LocalReceiverIds.create(), name)
                    val link = transport.open(owner, refresh, ::valid)
                    refresh = false
                    val result = listen(link, device, playback, commands, dirty, ::valid, status) {
                        // Replenish the retry budget only after an online heartbeat round trip.
                        retries = 0
                        renewed = false
                    }
                    if (valid()) status(result)
                    // An explicit handoff or an ambiguous acceptance ends this attempt. No race
                    // to reclaim the device on the next position sample or automatic queue move.
                    if (result != ReceiverStatus.IDLE) break
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    if (!valid()) break
                    val code = (error as? SpotifyApiException)?.statusCode
                    if (code == 401 && !renewed) {
                        renewed = true
                        refresh = true
                        continue
                    }
                    val retryable = error is IOException || error is ClosedReceiveChannelException ||
                        code != null && code in 500..599
                    if (!retryable || retries >= timing.backoffMs.size) {
                        status(when {
                            code == 429 -> ReceiverStatus.RATE_LIMITED
                            code == 401 || code == 403 -> ReceiverStatus.DENIED
                            error is SpotifySessionException -> ReceiverStatus.UNCONFIRMED
                            else -> ReceiverStatus.FAILED
                        })
                        break
                    }
                    status(ReceiverStatus.CONNECTING)
                    delay(timing.backoffMs[retries++])
                }
            }
        } finally {
            collect.cancel()
            dirty.cancel()
        }
    }

    private suspend fun listen(
        link: ConnectLink, device: ReceiverDevice, playback: ReceiverPlayback, commands: ReceiverCommands,
        dirty: Channel<Unit>, valid: () -> Boolean, status: (ReceiverStatus) -> Unit, stable: () -> Unit
    ): ReceiverStatus {
        var connection: String? = null
        try {
            if (!valid()) return ReceiverStatus.IDLE
            val id = withTimeoutOrNull(timing.helloMs) {
                var hello: String? = null
                while (valid() && hello == null) {
                    when (val event = link.events.receive()) {
                        is ConnectEvent.Hello -> hello = event.id
                        ConnectEvent.Ping -> if (!link.pulse(true)) throw IOException()
                        else -> Unit
                    }
                }
                hello
            } ?: throw IOException()
            if (!valid() || playback.snapshot()?.phase != WatchPhase.PLAYING) return ReceiverStatus.IDLE
            connection = id
            val session = Registration(link, id, device, playback, commands, valid, status, stable)
            return session.sync(dirty)
        } finally {
            link.acceptCommandsFor(null)
            link.close(connection, device.id)
        }
    }

    /** All frames, command dispatch and state PUTs are serialized on the caller's main dispatcher. */
    private inner class Registration(
        val link: ConnectLink, val id: String, val device: ReceiverDevice,
        val playback: ReceiverPlayback, val commands: ReceiverCommands,
        val valid: () -> Boolean, val status: (ReceiverStatus) -> Unit, val stable: () -> Unit
    ) {
        private var stamp = 0L
        private var requiresInstance = false
        private var acceptingFrom = Long.MAX_VALUE
        private var startedAt = 0L
        private var armed: Long? = null
        private var last: ReceiverState? = null
        private var receipt: ReceiverRequest? = null
        private var deadline = Long.MAX_VALUE
        private var pingAt = now() + timing.pingMs
        private var pongDue = Long.MAX_VALUE
        private var active = false
        private var sample = true
        private var correctPosition = false

        private fun arm(session: Long?) {
            armed = session
            link.acceptCommandsFor(session)
        }

        private fun observe(cluster: ConnectCluster): ReceiverStatus? {
            if (cluster.timestampMs < stamp) return null
            stamp = cluster.timestampMs
            val local = last
            val other = cluster.activeId != null && cluster.activeId != device.id
            if (local == null && cluster.allowsActivation) return null
            if (other) return ReceiverStatus.OTHER_ACTIVE
            if (cluster.activeId != device.id || cluster.check !is DeviceCheck.Active) {
                // The active PUT may have been accepted before its first full cluster arrives.
                if (local != null && !active && cluster.check == DeviceCheck.Inactive) return null
                return ReceiverStatus.UNCONFIRMED
            }
            if (local == null) return ReceiverStatus.UNCONFIRMED
            active = true
            val matchesInstance = cluster.playbackId?.let { it == device.playbackId } ?: !requiresInstance
            if (matchesInstance && cluster.playback?.id == local.song.id && playback.snapshot()?.session == local.session) {
                if (armed != local.session) {
                    acceptingFrom = now()
                    arm(local.session)
                    status(ReceiverStatus.ONLINE)
                }
                deadline = Long.MAX_VALUE
            } else if (armed != null) {
                arm(null)
                deadline = now() + timing.helloMs
                status(ReceiverStatus.CONNECTING)
            }
            return null
        }

        private fun event(event: ConnectEvent): ReceiverStatus? {
            if (!valid()) return ReceiverStatus.IDLE
            when (event) {
                is ConnectEvent.Update -> return observe(event.cluster)
                is ConnectEvent.Hello -> throw IOException()
                ConnectEvent.Ping -> if (!link.pulse(true)) throw IOException()
                ConnectEvent.Pong -> {
                    if (pongDue != Long.MAX_VALUE && armed != null) stable()
                    pongDue = Long.MAX_VALUE
                }
                is ConnectEvent.Command -> {
                    if (!link.connected()) throw IOException()
                    val phase = last?.phase
                    val accepted = commands.handle(event, device.id, armed, now(), playback) {
                        valid() && link.connected() && event.session == armed && event.receivedAt >= acceptingFrom &&
                            now() - event.receivedAt in 0L..3000L && playback.snapshot()?.phase == phase
                    }
                    if (!valid()) return ReceiverStatus.IDLE
                    if (!link.reply(event.request, accepted)) throw IOException()
                    if (accepted) sample = true
                }
            }
            return null
        }

        suspend fun sync(dirty: Channel<Unit>): ReceiverStatus {
            val initial = link.exchange(id, device.register(wall()), valid) ?: return ReceiverStatus.UNCONFIRMED
            if (!valid()) return ReceiverStatus.IDLE
            observe(initial)?.let { return it }
            while (valid()) {
                // Consider all buffered ownership updates before publishing, including those
                // which raced the inactive registration. Never reassert after another device wins.
                val incoming = link.events.tryReceive()
                if (incoming.isClosed) throw incoming.exceptionOrNull() ?: IOException()
                val buffered = incoming.getOrNull()
                if (buffered != null) {
                    event(buffered)?.let { return it }
                    continue
                }
                val time = now()
                if (time >= deadline) return ReceiverStatus.UNCONFIRMED
                if (time >= pongDue) throw IOException()
                if (time >= pingAt) {
                    if (!link.pulse(false)) throw IOException()
                    pingAt = time + timing.pingMs
                    pongDue = time + timing.pongMs
                    correctPosition = true
                    sample = true
                }
                if (dirty.tryReceive().isSuccess) sample = true
                if (sample) {
                    sample = false
                    publish()?.let { return it }
                    correctPosition = false
                    continue
                }
                val wait = minOf(pingAt, pongDue, deadline) - time
                val next = withTimeoutOrNull(wait) {
                    select<ConnectEvent?> {
                        link.events.onReceive { it }
                        dirty.onReceive { sample = true; null }
                    }
                }
                if (next != null) event(next)?.let { return it }
            }
            return ReceiverStatus.IDLE
        }

        private suspend fun publish(): ReceiverStatus? {
            val state = playback.snapshot()
            val previous = last
            if (previous == null && state?.phase != WatchPhase.PLAYING) return ReceiverStatus.IDLE
            if (state == null) {
                // Queue handoff, not a new device. The caller cancels us on terminal stop.
                arm(null)
                return null
            }
            val ack = commands.last
            if (previous?.copy(positionMs = state.positionMs) == state && receipt === ack &&
                (!correctPosition || state.phase != WatchPhase.PLAYING)) return null
            if (previous?.session != state.session) {
                requiresInstance = previous?.song?.id == state.song.id
                arm(null)
                deadline = now() + timing.helloMs
                status(ReceiverStatus.CONNECTING)
            } else if (previous.phase != state.phase) {
                // An earlier queued resume must not undo a more recent local pause.
                acceptingFrom = now()
            }
            val timestamp = wall()
            if (previous == null) startedAt = timestamp
            val request = device.publish(state, timestamp, startedAt, ack?.sender, ack?.messageId)
            if (!valid()) return ReceiverStatus.IDLE
            val response = link.exchange(id, request) { valid() && playback.snapshot()?.session == state.session }
            if (!valid()) return ReceiverStatus.IDLE
            last = state
            receipt = ack
            if (response != null) return observe(response)
            return null // 204: wait for a real cluster rather than treating HTTP as confirmation.
        }
    }
}

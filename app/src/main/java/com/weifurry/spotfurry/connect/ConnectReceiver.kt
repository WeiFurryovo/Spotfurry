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
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ClosedReceiveChannelException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.onTimeout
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
        current: () -> Boolean, status: (ReceiverReport) -> Unit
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
                    status(idle)
                    dirty.receive()
                    continue
                }
                status(connecting)
                val attempt = Attempt()
                try {
                    val device = ReceiverDevice(LocalReceiverIds.create(), name)
                    val link = transport.open(owner, refresh, ::valid)
                    refresh = false
                    val result = listen(link, device, playback, commands, dirty, ::valid, status, attempt) {
                        // Replenish the retry budget only after an online heartbeat round trip.
                        retries = 0
                        renewed = false
                    }
                    if (valid()) status(result)
                    // An explicit handoff or an ambiguous acceptance ends this attempt. No race
                    // to reclaim the device on the next position sample or automatic queue move.
                    if (result.status != ReceiverStatus.IDLE) break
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
                        status(attempt.failure(error, code))
                        break
                    }
                    status(connecting)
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
        dirty: Channel<Unit>, valid: () -> Boolean, status: (ReceiverReport) -> Unit, attempt: Attempt, stable: () -> Unit
    ): ReceiverReport {
        var connection: String? = null
        try {
            if (!valid()) return idle
            attempt.begin(ReceiverStage.HELLO)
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
            if (!valid() || playback.snapshot()?.phase != WatchPhase.PLAYING) return idle
            connection = id
            val session = Registration(link, id, device, playback, commands, valid, status, attempt, stable)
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
        val valid: () -> Boolean, val status: (ReceiverReport) -> Unit, val attempt: Attempt, val stable: () -> Unit
    ) {
        private var stamp = 0L
        private var requiresInstance = false
        private var acceptingFrom = Long.MAX_VALUE
        private var startedAt = 0L
        private var armed: Long? = null
        private var last: ReceiverState? = null
        private var receipt: ReceiverRequest? = null
        private var deadline = Long.MAX_VALUE
        private var waitingFor = ReceiverIssue.NO_SNAPSHOT
        private var pingAt = now() + timing.pingMs
        private var pongDue = Long.MAX_VALUE
        private var activationAllowed = false
        private var confirmed = false
        private var sample = true
        private var correctPosition = false

        private fun arm(session: Long?) {
            armed = session
            link.acceptCommandsFor(session)
        }

        private fun observe(cluster: ConnectCluster): ReceiverReport? {
            val local = last
            val other = cluster.activeId != null && cluster.activeId != device.id
            if (cluster.timestampMs < stamp) {
                // A missing timestamp cannot prove that a conflicting update is stale,
                // including a handoff queued while either PUT was in flight.
                if (cluster.timestampMs == 0L) {
                    val compatible = if (local == null) cluster.allowsActivation
                        else cluster.activeId == device.id && cluster.check is DeviceCheck.Active
                    if (!compatible) return if (other) ReceiverReport(ReceiverStatus.OTHER_ACTIVE)
                        else attempt.unconfirmed(ReceiverIssue.OWNERSHIP)
                }
                return null
            }
            stamp = cluster.timestampMs
            if (local == null && cluster.allowsActivation) {
                activationAllowed = true
                return null
            }
            if (other) return ReceiverReport(ReceiverStatus.OTHER_ACTIVE)
            if (cluster.activeId != device.id || cluster.check !is DeviceCheck.Active) {
                // The active PUT may have been accepted before its first full cluster arrives.
                if (local != null && !confirmed && cluster.check == DeviceCheck.Inactive) {
                    waitingFor = if (cluster.devices.any { it.id == device.id }) ReceiverIssue.INACTIVE
                        else ReceiverIssue.NOT_LISTED
                    return null
                }
                return attempt.unconfirmed(if (cluster.check == DeviceCheck.Restricted) ReceiverIssue.PERMISSION
                    else ReceiverIssue.OWNERSHIP)
            }
            if (local == null) return attempt.unconfirmed(ReceiverIssue.OWNERSHIP)
            val matchesInstance = cluster.playbackId?.let { it == device.playbackId } ?: !requiresInstance
            val mismatch = when {
                !matchesInstance -> ReceiverIssue.INSTANCE
                cluster.playback?.id != local.song.id -> ReceiverIssue.TRACK
                playback.snapshot()?.session != local.session -> ReceiverIssue.CHANGED
                else -> null
            }
            if (mismatch == null) {
                confirmed = true
                if (armed != local.session) {
                    acceptingFrom = now()
                    arm(local.session)
                    status(ReceiverReport(ReceiverStatus.ONLINE))
                }
                deadline = Long.MAX_VALUE
                attempt.begin(ReceiverStage.LIVE)
            } else {
                waitingFor = mismatch
                if (armed != null) {
                    arm(null)
                    deadline = now() + timing.helloMs
                    status(connecting)
                }
            }
            return null
        }

        private fun event(event: ConnectEvent): ReceiverReport? {
            if (!valid()) return idle
            if (now() >= deadline) return attempt.unconfirmed(waitingFor)
            when (event) {
                is ConnectEvent.Update -> {
                    attempt.pushed = true
                    return observe(event.cluster)
                }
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
                    if (!valid()) return idle
                    if (!link.reply(event.request, accepted)) throw IOException()
                    if (accepted) sample = true
                }
            }
            return null
        }

        @OptIn(ExperimentalCoroutinesApi::class)
        suspend fun sync(dirty: Channel<Unit>): ReceiverReport {
            val initial = put(ReceiverStage.REGISTER, device.register(wall()), valid)
            if (!valid()) return idle
            // An ACK is not an idle account. Wait on the same Dealer connection for one real
            // ownership snapshot, without extending the deadline on pings or player changes.
            deadline = now() + timing.helloMs
            if (initial != null) observe(initial)?.let { return it }
            while (valid()) {
                val time = now()
                if (time >= deadline) return attempt.unconfirmed(waitingFor)
                // Consider all buffered ownership updates before publishing, including those
                // which raced the inactive registration. Never reassert after another device wins.
                val incoming = link.events.tryReceive()
                if (incoming.isClosed) throw incoming.exceptionOrNull() ?: IOException()
                val buffered = incoming.getOrNull()
                if (buffered != null) {
                    event(buffered)?.let { return it }
                    continue
                }
                if (time >= pongDue) throw IOException()
                if (time >= pingAt) {
                    if (!link.pulse(false)) throw IOException()
                    pingAt = time + timing.pingMs
                    pongDue = time + timing.pongMs
                    correctPosition = true
                    sample = true
                }
                if (dirty.tryReceive().isSuccess) sample = true
                if (!activationAllowed) {
                    if (playback.snapshot()?.phase != WatchPhase.PLAYING) return idle
                } else if (!confirmed && last != null) {
                    // Don't reassert the active PUT or restart its deadline while awaiting the
                    // first echo. A different local session may not inherit this attempt.
                    val state = playback.snapshot() ?: return idle
                    if (state.session != last?.session) return attempt.unconfirmed(ReceiverIssue.CHANGED)
                } else if (sample) {
                    sample = false
                    publish()?.let { return it }
                    correctPosition = false
                    continue
                }
                // A timeout competes with channel receives in the select itself. Don't cancel
                // a receive that has already removed an ownership update from the channel.
                val wait = minOf(pingAt, pongDue, deadline) - time
                val next = select<ConnectEvent?> {
                    link.events.onReceive { it }
                    dirty.onReceive { sample = true; null }
                    onTimeout(wait) { null }
                }
                if (next != null) event(next)?.let { return it }
            }
            return idle
        }

        private suspend fun put(
            stage: ReceiverStage, request: ConnectRequest, current: () -> Boolean
        ): ConnectCluster? {
            attempt.begin(stage)
            return try {
                link.exchange(id, request, current).also { attempt.ackOnly = it == null }
            } finally {
                attempt.http = link.deviceHttpStatus
            }
        }

        private suspend fun publish(): ReceiverReport? {
            val state = playback.snapshot()
            val previous = last
            if (previous == null && state?.phase != WatchPhase.PLAYING) return idle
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
                waitingFor = ReceiverIssue.NO_ECHO
                deadline = now() + timing.helloMs
                status(connecting)
            } else if (previous.phase != state.phase) {
                // An earlier queued resume must not undo a more recent local pause.
                acceptingFrom = now()
            }
            val timestamp = wall()
            if (previous == null) startedAt = timestamp
            val request = device.publish(state, timestamp, startedAt, ack?.sender, ack?.messageId)
            if (!valid()) return idle
            // The confirmation budget includes the active PUT. A completed PUT with a null
            // body is distinct from our own timeout; external cancellation still propagates.
            var response: ConnectCluster? = null
            suspend fun send() {
                response = put(ReceiverStage.PUBLISH, request) {
                    valid() && playback.snapshot()?.session == state.session
                }
            }
            if (deadline == Long.MAX_VALUE) send()
            else if (withTimeoutOrNull(deadline - now()) { send() } == null) {
                return attempt.unconfirmed(waitingFor)
            }
            if (!valid()) return idle
            if (now() >= deadline) return attempt.unconfirmed(waitingFor)
            last = state
            receipt = ack
            return response?.let(::observe) // An ACK alone cannot arm controls.
        }
    }

    private class Attempt {
        private var stage = ReceiverStage.SESSION
        var http: Int? = null
        var ackOnly = false
        var pushed = false

        fun begin(next: ReceiverStage) {
            stage = next
            http = null
            ackOnly = false
            pushed = false
        }

        fun unconfirmed(issue: ReceiverIssue) = ReceiverReport(
            ReceiverStatus.UNCONFIRMED, issue, stage, http, ackOnly, pushed
        )

        fun failure(error: Exception, code: Int?): ReceiverReport {
            if (error is SpotifySessionException) return unconfirmed(when (error.reason) {
                "DATA" -> ReceiverIssue.DATA
                "CHANGED" -> ReceiverIssue.CHANGED
                "LOCAL_UNAVAILABLE" -> ReceiverIssue.ACCOUNT
                else -> ReceiverIssue.REQUEST
            })
            val status = when (code) {
                429 -> ReceiverStatus.RATE_LIMITED
                401, 403 -> ReceiverStatus.DENIED
                else -> ReceiverStatus.FAILED
            }
            return ReceiverReport(status, if (code == null) ReceiverIssue.LINK else ReceiverIssue.REQUEST, stage, code)
        }
    }

    private companion object {
        val idle = ReceiverReport(ReceiverStatus.IDLE)
        val connecting = ReceiverReport(ReceiverStatus.CONNECTING)
    }
}

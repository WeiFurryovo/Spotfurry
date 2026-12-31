package com.weifurry.spotfurry.connect

import com.weifurry.spotfurry.data.spotify.LibraryBinding
import com.weifurry.spotfurry.data.spotify.LibraryOrigin
import com.weifurry.spotfurry.data.spotify.SpotifyApiException
import com.weifurry.spotfurry.data.spotify.SpotifySessionException
import com.weifurry.spotfurry.playback.WatchPhase
import java.io.IOException
import kotlin.math.abs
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

/**
 * Opt-in Desktop Spotify Connect device receiver, aligned with Flutify's `ConnectStateDevice`
 * (librespot protocol):
 * 1. Connects to Dealer and registers immediately with Protobuf `NEW_DEVICE`.
 * 2. Activates immediately with Protobuf `PLAYER_STATE_CHANGED` once registered while playing.
 * 3. Uses an 8-second takeover grace window (`takeoverGraceMs`) to ignore stale pushes; if another
 *    device takes over afterward, pauses the watch, marks `/inactive?notify=false`, and waits for
 *    explicit local playback to resume before reconnecting.
 * 4. Replies to remote control commands and immediately reports state with command receipt.
 */
internal class ConnectReceiver(
    private val transport: ConnectTransport,
    private val name: String,
    private val timing: ConnectTiming = ConnectTiming(),
    private val now: () -> Long = ::connectClockMs,
    private val wall: () -> Long = System::currentTimeMillis,
    private val deviceId: () -> String = LocalReceiverIds::create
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
        var handedOff = false
        try {
            while (valid()) {
                if (playback.snapshot()?.phase != WatchPhase.PLAYING) {
                    if (!handedOff) status(idle)
                    dirty.receive()
                    continue
                }
                handedOff = false
                status(connecting)
                val attempt = Attempt()
                try {
                    val id = deviceId()
                    LocalReceiverIds.register(id)
                    val device = ReceiverDevice(id, name)
                    val link = transport.open(owner, refresh, ::valid)
                    refresh = false
                    val result = listen(link, device, playback, commands, dirty, ::valid, status, attempt) {
                        retries = 0
                        renewed = false
                    }
                    if (valid()) status(result)
                    when (result.status) {
                        ReceiverStatus.IDLE -> continue
                        ReceiverStatus.OTHER_ACTIVE -> {
                            // Another device took over and watch playback was paused. Stay disconnected
                            // until the user explicitly starts playing on the watch again.
                            if (playback.snapshot()?.phase == WatchPhase.PLAYING) break
                            handedOff = true
                            continue
                        }
                        else -> break
                    }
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
            val session = DeviceSession(link, id, device, playback, commands, valid, status, attempt, stable)
            return session.sync(dirty)
        } finally {
            link.acceptCommandsFor(null)
            link.close(connection, device.id)
        }
    }

    /** All frames, command dispatch and state PUTs are serialized on the caller's dispatcher. */
    private inner class DeviceSession(
        val link: ConnectLink, val id: String, val device: ReceiverDevice,
        val playback: ReceiverPlayback, val commands: ReceiverCommands,
        val valid: () -> Boolean, val status: (ReceiverReport) -> Unit, val attempt: Attempt, val stable: () -> Unit
    ) {
        private var armed: Long? = null
        private var acceptingFrom = Long.MAX_VALUE
        private var activeSinceMono = 0L
        private var startedAtWall = 0L
        private var takeoverSeen = false

        private var lastState: ReceiverState? = null
        private var lastSignature: String? = null
        private var reportedPositionMs = 0L
        private var reportedAtMono = 0L
        private var reportedPlaying = false

        // Command de-duplication spans reconnects, but a new connection must not
        // claim a command receipt belonging to an earlier connection.
        private val inheritedReceipt = commands.last
        private var lastReceipt: ReceiverRequest? = null

        private var pingAt = now() + timing.pingMs
        private var pongDue = Long.MAX_VALUE
        private var forceReport = true

        private fun arm(session: Long?) {
            if (armed != session) {
                armed = session
                acceptingFrom = if (session != null) now() else Long.MAX_VALUE
                link.acceptCommandsFor(session)
            }
        }

        private suspend fun put(stage: ReceiverStage, request: ConnectRequest): ConnectCluster? {
            attempt.begin(stage)
            return try {
                link.exchange(id, request, valid)
            } finally {
                attempt.http = link.deviceHttpStatus
            }
        }

        private suspend fun handleActiveDevice(activeId: String?): ReceiverReport? {
            if (activeSinceMono == 0L || activeId.isNullOrEmpty()) return null
            if (activeId == device.id) {
                takeoverSeen = true
                return null
            }
            // Flutify's takeover grace window: ignore stale pushes still naming the previous
            // device right after we activated.
            if (!takeoverSeen && now() - activeSinceMono < timing.takeoverGraceMs) return null
            arm(null)
            playback.snapshot()?.let { playback.execute(it.session, ReceiverAction.Pause) }
            runCatching { link.exchange(id, device.deactivate()) { true } }
            return ReceiverReport(ReceiverStatus.OTHER_ACTIVE)
        }

        private suspend fun handleEvent(event: ConnectEvent): ReceiverReport? {
            if (!valid()) return idle
            when (event) {
                is ConnectEvent.ActiveDevice -> return handleActiveDevice(event.activeDeviceId)
                is ConnectEvent.Update -> return handleActiveDevice(event.cluster.activeId)
                is ConnectEvent.Hello -> throw IOException()
                ConnectEvent.Ping -> if (!link.pulse(true)) throw IOException()
                ConnectEvent.Pong -> {
                    if (pongDue != Long.MAX_VALUE && armed != null) stable()
                    pongDue = Long.MAX_VALUE
                }
                is ConnectEvent.Command -> {
                    if (!link.connected()) throw IOException()
                    val phase = lastState?.phase
                    val accepted = commands.handle(event, device.id, armed, now(), playback) {
                        valid() && link.connected() && event.session == armed && event.receivedAt >= acceptingFrom &&
                            now() - event.receivedAt in 0L..3000L && playback.snapshot()?.phase == phase
                    }
                    if (!valid()) return idle
                    if (!link.reply(event.request, accepted)) throw IOException()
                    if (accepted) {
                        // Force an immediate PUT with command receipt, matching Flutify `_onRequest`.
                        lastSignature = null
                        forceReport = true
                    }
                }
            }
            return null
        }

        private fun differs(state: ReceiverState, ack: ReceiverRequest?, monoNow: Long): Boolean {
            if (forceReport || lastState == null) return true
            if (state.signature() != lastSignature) return true
            if (ack !== lastReceipt) return true
            val expected = if (reportedPlaying) {
                reportedPositionMs + (monoNow - reportedAtMono).coerceAtLeast(0L)
            } else {
                reportedPositionMs
            }
            return abs(state.positionMs - expected) > timing.seekToleranceMs
        }

        private suspend fun publish(): ReceiverReport? {
            val state = playback.snapshot()
            val previous = lastState
            if (previous == null && state?.phase != WatchPhase.PLAYING) return idle
            if (state == null) {
                // Brief gap during local track handoff; stay connected while commands are disarmed.
                arm(null)
                return null
            }
            val monoNow = now()
            val ack = commands.last?.takeUnless { it === inheritedReceipt }
            if (!differs(state, ack, monoNow)) return null

            val wallNow = wall()
            if (previous == null) {
                activeSinceMono = monoNow
                startedAtWall = wallNow
                takeoverSeen = false
            } else if (previous.phase != state.phase) {
                // An earlier queued resume must not undo a more recent local pause.
                acceptingFrom = monoNow
            }

            attempt.upload = when {
                previous == null -> ReceiverIssue.FIRST_PUT
                ack != null && lastReceipt !== ack -> ReceiverIssue.RECEIPT_PUT
                previous.session != state.session -> ReceiverIssue.TRACK_PUT
                else -> ReceiverIssue.STATE_PUT
            }

            val request = device.publish(state, wallNow, startedAtWall, ack?.sender, ack?.messageId)
            if (!valid()) return idle
            val response = put(ReceiverStage.PUBLISH, request)
            if (!valid()) return idle

            lastState = state
            lastSignature = state.signature()
            lastReceipt = ack
            reportedPositionMs = state.positionMs
            reportedAtMono = now()
            reportedPlaying = state.phase == WatchPhase.PLAYING
            forceReport = false

            arm(state.session)
            status(ReceiverReport(ReceiverStatus.ONLINE))
            attempt.begin(ReceiverStage.LIVE)
            if (previous == null) stable()

            return response?.activeId?.let { handleActiveDevice(it) }
        }

        @OptIn(ExperimentalCoroutinesApi::class)
        suspend fun sync(dirty: Channel<Unit>): ReceiverReport {
            if (playback.snapshot()?.phase != WatchPhase.PLAYING) return idle
            // Step 1: Register as NEW_DEVICE with pure Protobuf (matching Flutify `_register`).
            // HTTP 2xx marks the device registered immediately — no fragile preflight gates.
            put(ReceiverStage.REGISTER, device.register(wall()))
            if (!valid()) return idle

            // Step 2: Activate immediately and enter steady-state sync loop.
            while (valid()) {
                val incoming = link.events.tryReceive()
                if (incoming.isClosed) throw incoming.exceptionOrNull() ?: IOException()
                val buffered = incoming.getOrNull()
                if (buffered != null) {
                    handleEvent(buffered)?.let { return it }
                    continue
                }

                val time = now()
                if (time >= pongDue) throw IOException()
                if (time >= pingAt) {
                    if (!link.pulse(false)) throw IOException()
                    pingAt = time + timing.pingMs
                    pongDue = time + timing.pongMs
                    if (lastState?.phase == WatchPhase.PLAYING) forceReport = true
                }

                if (dirty.tryReceive().isSuccess) {
                    // Snapshot may have changed; publish() checks differs() to avoid redundant PUTs.
                }

                publish()?.let { return it }

                val wait = (minOf(pingAt, pongDue) - now()).coerceAtLeast(1L)
                val next = select<ConnectEvent?> {
                    link.events.onReceive { it }
                    dirty.onReceive { null }
                    onTimeout(wait) { null }
                }
                if (next != null) handleEvent(next)?.let { return it }
            }
            return idle
        }
    }

    private class Attempt {
        private var stage = ReceiverStage.SESSION
        var http: Int? = null
        var upload = ReceiverIssue.REQUEST

        fun begin(next: ReceiverStage) {
            stage = next
            http = null
        }

        fun failure(error: Exception, code: Int?): ReceiverReport {
            if (error is UploadRejected) return ReceiverReport(
                ReceiverStatus.FAILED, upload, stage, 400, hint = error.hint
            )
            if (stage == ReceiverStage.PUBLISH && code == 400) return ReceiverReport(
                ReceiverStatus.FAILED, ReceiverIssue.CHANNEL, stage, code
            )
            if (error is SpotifySessionException) return ReceiverReport(
                ReceiverStatus.UNCONFIRMED,
                when (error.reason) {
                    "DATA" -> ReceiverIssue.DATA
                    "CHANGED" -> ReceiverIssue.CHANGED
                    "LOCAL_UNAVAILABLE" -> ReceiverIssue.ACCOUNT
                    else -> ReceiverIssue.REQUEST
                },
                stage, http
            )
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

package com.weifurry.spotfurry.spotifysoloist

import com.weifurry.spotfurry.playback.WatchPhase
import com.weifurry.spotfurry.playback.WatchSource
import com.weifurry.spotfurry.playback.WatchTrack
import com.weifurry.spotfurry.playback.watchPlayback
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import androidx.annotation.OptIn
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.HttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.session.CommandButton
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionError
import androidx.media3.session.SessionResult
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import com.google.common.util.concurrent.SettableFuture
import com.weifurry.spotfurry.audio.AudioOutputPolicy
import com.weifurry.spotfurry.presentation.MainActivity
import java.io.IOException
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * Single-owner foreground Media3 [MediaSessionService] for Spotify Soloist Cloud Bridge playback.
 *
 * Drives the user's private Soloist Bridge (`/api/play`, `/api/pause`, `/api/resume`, `/api/stop`,
 * `/api/status`) and plays the low-latency MP3/AAC live stream (`/stream?gen=...`) via Media3
 * ExoPlayer with `Authorization: Bearer <token>` passed strictly in HTTP request headers.
 */
@OptIn(UnstableApi::class)
class SpotifySoloistAudioService : MediaSessionService() {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val controlExecutor: ExecutorService =
        Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "spotfurry-soloist-ctrl").apply { isDaemon = true }
        }
    private val pollExecutor: ExecutorService =
        Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "spotfurry-soloist-poll").apply { isDaemon = true }
        }

    private lateinit var audioManager: AudioManager
    private lateinit var credentialStore: SoloistCredentialStore
    private lateinit var bridgeClient: SoloistBridgeClient

    private var exoPlayer: ExoPlayer? = null
    private var mediaSession: MediaSession? = null
    private var stateMachine: SpotifySoloistStateMachine? = null
    private val publisher = watchPlayback.Publisher(
        WatchSource.SOLOIST,
        stop = { stateMachine?.stop() },
        pause = { stateMachine?.pause() }
    )


    private var activeGeneration: Int = 0
    private var internalMutation: Boolean = false
    private var noisyReceiverRegistered: Boolean = false
    private var deviceCallbackRegistered: Boolean = false
    private var statusPollScheduled: Boolean = false
    private var statusPollInFlight: Boolean = false
    private var consecutivePollFailures: Int = 0
    private var pendingProbeFutures: MutableList<SettableFuture<SessionResult>> = mutableListOf()

    private val noisyReceiver =
        object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                if (intent?.action == AudioManager.ACTION_AUDIO_BECOMING_NOISY) {
                    mainHandler.post { stateMachine?.onOutputDisconnected() }
                }
            }
        }

    private val audioDeviceCallback =
        object : AudioDeviceCallback() {
            override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>?) {
                if (AudioOutputPolicy.didExternalHeadphonesDisconnect(removedDevices, audioManager) ||
                    !hasAllowedMediaOutput()
                ) {
                    stateMachine?.onOutputDisconnected()
                }
            }
        }

    private val statusPollRunnable =
        object : Runnable {
            override fun run() {
                statusPollScheduled = false
                val machine = stateMachine ?: return
                val current = machine.snapshot
                if (current.phase != SoloistPlaybackPhase.PLAYING &&
                    current.phase != SoloistPlaybackPhase.BUFFERING
                ) {
                    return
                }
                if (statusPollInFlight) {
                    scheduleNextStatusPoll()
                    return
                }
                statusPollInFlight = true
                val pollGen = activeGeneration
                pollExecutor.execute {
                    try {
                        val status = bridgeClient.fetchStatus()
                        mainHandler.post {
                            statusPollInFlight = false
                            consecutivePollFailures = 0
                            if (activeGeneration == pollGen) {
                                stateMachine?.onRemoteStatusUpdate(pollGen, status)
                            }
                            syncStatusPolling(stateMachine?.snapshot?.phase)
                        }
                    } catch (e: SoloistUnauthorizedException) {
                        val msg = sanitizeSoloistError(e)
                        mainHandler.post {
                            statusPollInFlight = false
                            if (activeGeneration == pollGen) {
                                stopLocalPlayer()
                                stateMachine?.onRemoteCommandFailed(pollGen, msg)
                            }
                        }
                    } catch (e: Exception) {
                        val msg = sanitizeSoloistError(e)
                        mainHandler.post {
                            statusPollInFlight = false
                            consecutivePollFailures += 1
                            if (activeGeneration == pollGen &&
                                consecutivePollFailures >= MAX_CONSECUTIVE_POLL_FAILURES
                            ) {
                                stopLocalPlayer()
                                stateMachine?.onRemoteCommandFailed(pollGen, msg)
                            } else {
                                syncStatusPolling(stateMachine?.snapshot?.phase)
                            }
                        }
                    }
                }
            }
        }

    override fun onCreate() {
        super.onCreate()
        audioManager = getSystemService(AudioManager::class.java)
        credentialStore = SoloistCredentialStore(this)
        bridgeClient = SoloistBridgeClient(credentialStore)

        val loadControl =
            DefaultLoadControl.Builder()
                .setBufferDurationsMs(
                    /* minBufferMs= */ 1_500,
                    /* maxBufferMs= */ 6_000,
                    /* bufferForPlaybackMs= */ 600,
                    /* bufferForPlaybackAfterRebufferMs= */ 1_000
                )
                .build()

        val audioAttributes =
            AudioAttributes.Builder()
                .setUsage(C.USAGE_MEDIA)
                .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
                .build()

        val defaultHttpFactory =
            DefaultHttpDataSource.Factory()
                .setConnectTimeoutMs(STREAM_CONNECT_TIMEOUT_MS)
                .setReadTimeoutMs(STREAM_READ_TIMEOUT_MS)
                .setAllowCrossProtocolRedirects(false)

        val player =
            ExoPlayer.Builder(this)
                .setMediaSourceFactory(ProgressiveMediaSource.Factory(defaultHttpFactory))
                .setLoadControl(loadControl)
                .setAudioAttributes(audioAttributes, /* handleAudioFocus= */ true)
                .setHandleAudioBecomingNoisy(true)
                .setWakeMode(C.WAKE_MODE_NETWORK)
                .build()
        exoPlayer = player

        val backend =
            object : SoloistPlaybackBackend {
                override fun hasAllowedOutput(): Boolean = hasAllowedMediaOutput()

                override fun loadStoredConfig(): SoloistStoredConfig? =
                    runCatching { credentialStore.load() }.getOrNull()

                override fun startRemotePlay(
                    item: SoloistTrackItem,
                    queueUris: List<String>,
                    generation: Int
                ) {
                    activeGeneration = generation
                    consecutivePollFailures = 0
                    stopLocalPlayer()
                    controlExecutor.execute {
                        try {
                            val config =
                                credentialStore.load()
                                    ?: throw IllegalStateException(SpotifySoloistStateMachine.UNPAIRED_MESSAGE)
                            val status = bridgeClient.play(uri = item.uri, queueUris = queueUris)
                            mainHandler.post {
                                if (activeGeneration != generation) return@post
                                val updated = stateMachine?.onRemotePlayStarted(generation, status) ?: return@post
                                if (updated.phase == SoloistPlaybackPhase.BUFFERING) {
                                    openLiveStream(
                                        config = config,
                                        streamGen = status.streamGen,
                                        trackUri = updated.trackUri,
                                        title = updated.title,
                                        artist = updated.artist
                                    )
                                }
                            }
                        } catch (e: Exception) {
                            val msg = sanitizeSoloistError(e)
                            mainHandler.post {
                                stateMachine?.onRemoteCommandFailed(generation, msg)
                            }
                        }
                    }
                }

                override fun pauseRemoteAndPlayer(generation: Int) {
                    activeGeneration = generation
                    cancelStatusPolling()
                    stopLocalPlayer()
                    controlExecutor.execute {
                        runCatching {
                            if (credentialStore.hasConfig()) {
                                bridgeClient.pause()
                            }
                        }
                    }
                }

                override fun resumeRemoteAndPlayer(generation: Int) {
                    activeGeneration = generation
                    consecutivePollFailures = 0
                    stopLocalPlayer()
                    controlExecutor.execute {
                        try {
                            val config =
                                credentialStore.load()
                                    ?: throw IllegalStateException(SpotifySoloistStateMachine.UNPAIRED_MESSAGE)
                            val status = bridgeClient.resume()
                            mainHandler.post {
                                if (activeGeneration != generation) return@post
                                val updated = stateMachine?.onRemotePlayStarted(generation, status) ?: return@post
                                if (updated.phase == SoloistPlaybackPhase.BUFFERING) {
                                    openLiveStream(
                                        config = config,
                                        streamGen = status.streamGen,
                                        trackUri = updated.trackUri,
                                        title = updated.title,
                                        artist = updated.artist
                                    )
                                }
                            }
                        } catch (e: Exception) {
                            val msg = sanitizeSoloistError(e)
                            mainHandler.post {
                                stateMachine?.onRemoteCommandFailed(generation, msg)
                            }
                        }
                    }
                }

                override fun stopPlayerOnly() {
                    cancelStatusPolling()
                    stopLocalPlayer()
                }

                override fun stopRemoteAndRelease() {
                    activeGeneration += 1
                    cancelStatusPolling()
                    stopLocalPlayer()
                    controlExecutor.execute {
                        runCatching {
                            if (credentialStore.hasConfig()) {
                                bridgeClient.stop()
                            }
                        }
                    }
                    ServiceCompat.stopForeground(
                        this@SpotifySoloistAudioService,
                        ServiceCompat.STOP_FOREGROUND_REMOVE
                    )
                    stopSelf()
                }

                override fun probeRemoteStatus(generation: Int) {
                    controlExecutor.execute {
                        try {
                            val status = bridgeClient.fetchStatus()
                            mainHandler.post {
                                val updated = stateMachine?.onProbeSucceeded(status) ?: return@post
                                resolvePendingProbes(updated)
                            }
                        } catch (e: Exception) {
                            val msg = sanitizeSoloistError(e)
                            mainHandler.post {
                                val updated = stateMachine?.onProbeFailed(msg) ?: return@post
                                resolvePendingProbes(updated)
                            }
                        }
                    }
                }
            }

        val machine = SpotifySoloistStateMachine(backend = backend, onStateChanged = ::onSnapshotUpdated)
        stateMachine = machine

        player.addListener(
            object : Player.Listener {
                override fun onPlaybackStateChanged(playbackState: Int) {
                    if (internalMutation) return
                    val gen = activeGeneration
                    when (playbackState) {
                        Player.STATE_BUFFERING -> machine.onPlayerBuffering(gen)
                        Player.STATE_READY -> {
                            if (player.isPlaying) {
                                machine.onPlayerPlaying(gen)
                            } else if (player.playWhenReady &&
                                player.playbackSuppressionReason != Player.PLAYBACK_SUPPRESSION_REASON_NONE
                            ) {
                                machine.onPlayerBuffering(gen)
                            }
                        }
                        Player.STATE_ENDED -> machine.onPlayerEnded(gen)
                        else -> Unit
                    }
                }

                override fun onIsPlayingChanged(isPlaying: Boolean) {
                    if (internalMutation) return
                    val gen = activeGeneration
                    if (isPlaying) {
                        machine.onPlayerPlaying(gen)
                    } else if (player.playbackState == Player.STATE_READY && !player.playWhenReady) {
                        machine.onPlayerPausedBySystem(gen)
                    }
                }

                override fun onPlayerError(error: PlaybackException) {
                    if (internalMutation) return
                    val gen = activeGeneration
                    val msg = sanitizeSoloistError(error)
                    stopLocalPlayer()
                    machine.onPlayerError(gen, msg)
                }
            }
        )

        val forwardingPlayer =
            object : ForwardingPlayer(player) {
                override fun play() {
                    val current = machine.snapshot
                    when (current.phase) {
                        SoloistPlaybackPhase.PAUSED -> machine.resume()
                        SoloistPlaybackPhase.IDLE,
                        SoloistPlaybackPhase.ENDED,
                        SoloistPlaybackPhase.ERROR -> machine.replayCurrent()
                        else -> Unit
                    }
                }

                override fun pause() {
                    machine.pause()
                }

                override fun setPlayWhenReady(playWhenReady: Boolean) {
                    if (playWhenReady) play() else pause()
                }

                override fun stop() {
                    machine.stop()
                }

                override fun seekToNext() {
                    machine.skipNext()
                }

                override fun seekToNextMediaItem() {
                    machine.skipNext()
                }

                override fun seekToPrevious() {
                    machine.skipPrevious()
                }

                override fun seekToPreviousMediaItem() {
                    machine.skipPrevious()
                }
            }

        val sessionActivity =
            PendingIntent.getActivity(
                this,
                0,
                Intent(this, MainActivity::class.java).apply {
                    flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
                },
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )

        val stopButton =
            CommandButton.Builder(CommandButton.ICON_STOP)
                .setDisplayName("停止")
                .setSessionCommand(SessionCommand(ACTION_SOLOIST_STOP, Bundle.EMPTY))
                .build()

        val customCommands =
            listOf(
                ACTION_SOLOIST_PLAY_QUEUE,
                ACTION_SOLOIST_REPLAY,
                ACTION_SOLOIST_PAUSE,
                ACTION_SOLOIST_RESUME,
                ACTION_SOLOIST_NEXT,
                ACTION_SOLOIST_PREVIOUS,
                ACTION_SOLOIST_STOP,
                ACTION_SOLOIST_PROBE,
                ACTION_SOLOIST_CLEAR_AUTH,
                ACTION_SOLOIST_SYNC
            )

        mediaSession =
            MediaSession.Builder(this, forwardingPlayer)
                .setId(SESSION_ID)
                .setSessionActivity(sessionActivity)
                .setMediaButtonPreferences(listOf(stopButton))
                .setCallback(
                    object : MediaSession.Callback {
                        override fun onConnect(
                            session: MediaSession,
                            controller: MediaSession.ControllerInfo
                        ): MediaSession.ConnectionResult {
                            val sessionCommands =
                                MediaSession.ConnectionResult.DEFAULT_SESSION_COMMANDS
                                    .buildUpon()
                                    .apply {
                                        customCommands.forEach {
                                            add(SessionCommand(it, Bundle.EMPTY))
                                        }
                                    }
                                    .build()
                            return MediaSession.ConnectionResult.AcceptedResultBuilder(session, controller)
                                .setAvailableSessionCommands(sessionCommands)
                                .build()
                        }

                        override fun onCustomCommand(
                            session: MediaSession,
                            controller: MediaSession.ControllerInfo,
                            customCommand: SessionCommand,
                            args: Bundle
                        ): ListenableFuture<SessionResult> {
                            return when (customCommand.customAction) {
                                ACTION_SOLOIST_PLAY_QUEUE -> {
                                    val (items, startIndex) = decodeQueueArgs(args)
                                    Futures.immediateFuture(
                                        SessionResult(
                                            SessionResult.RESULT_SUCCESS,
                                            machine.playQueue(items, startIndex).toBundle()
                                        )
                                    )
                                }
                                ACTION_SOLOIST_REPLAY ->
                                    Futures.immediateFuture(
                                        SessionResult(
                                            SessionResult.RESULT_SUCCESS,
                                            machine.replayCurrent().toBundle()
                                        )
                                    )
                                ACTION_SOLOIST_PAUSE ->
                                    Futures.immediateFuture(
                                        SessionResult(
                                            SessionResult.RESULT_SUCCESS,
                                            machine.pause().toBundle()
                                        )
                                    )
                                ACTION_SOLOIST_RESUME ->
                                    Futures.immediateFuture(
                                        SessionResult(
                                            SessionResult.RESULT_SUCCESS,
                                            machine.resume().toBundle()
                                        )
                                    )
                                ACTION_SOLOIST_NEXT ->
                                    Futures.immediateFuture(
                                        SessionResult(
                                            SessionResult.RESULT_SUCCESS,
                                            machine.skipNext().toBundle()
                                        )
                                    )
                                ACTION_SOLOIST_PREVIOUS ->
                                    Futures.immediateFuture(
                                        SessionResult(
                                            SessionResult.RESULT_SUCCESS,
                                            machine.skipPrevious().toBundle()
                                        )
                                    )
                                ACTION_SOLOIST_STOP ->
                                    Futures.immediateFuture(
                                        SessionResult(
                                            SessionResult.RESULT_SUCCESS,
                                            machine.stop().toBundle()
                                        )
                                    )
                                ACTION_SOLOIST_PROBE -> probeStatusFuture(machine)
                                ACTION_SOLOIST_CLEAR_AUTH -> {
                                    val previousConfig = runCatching { credentialStore.load() }.getOrNull()
                                    runCatching { credentialStore.clear() }
                                    val cleared = machine.clearConfig()
                                    if (previousConfig != null) {
                                        controlExecutor.execute {
                                            runCatching {
                                                SoloistBridgeClient(
                                                    object : SoloistConfigStore {
                                                        override fun load(): SoloistStoredConfig = previousConfig
                                                        override fun save(config: SoloistStoredConfig) = Unit
                                                        override fun clear() = Unit
                                                    }
                                                ).stop()
                                            }
                                        }
                                    }
                                    Futures.immediateFuture(
                                        SessionResult(
                                            SessionResult.RESULT_SUCCESS,
                                            cleared.toBundle()
                                        )
                                    )
                                }
                                ACTION_SOLOIST_SYNC ->
                                    Futures.immediateFuture(
                                        SessionResult(
                                            SessionResult.RESULT_SUCCESS,
                                            machine.refreshState().toBundle()
                                        )
                                    )
                                else ->
                                    Futures.immediateFuture(
                                        SessionResult(SessionError.ERROR_NOT_SUPPORTED)
                                    )
                            }
                        }
                    }
                )
                .build()

        onSnapshotUpdated(machine.snapshot)

        ContextCompat.registerReceiver(
            this,
            noisyReceiver,
            IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY),
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
        noisyReceiverRegistered = true

        audioManager.registerAudioDeviceCallback(audioDeviceCallback, mainHandler)
        deviceCallbackRegistered = true
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? =
        mediaSession

    override fun onTaskRemoved(rootIntent: Intent?) {
        val current = stateMachine?.snapshot
        if (current == null || current.phase != SoloistPlaybackPhase.PLAYING) {
            stateMachine?.stop()
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    override fun onDestroy() {
        publisher.close()
        cancelStatusPolling()
        resolvePendingProbes(stateMachine?.snapshot ?: SoloistPlaybackSnapshot())
        if (deviceCallbackRegistered) {
            audioManager.unregisterAudioDeviceCallback(audioDeviceCallback)
            deviceCallbackRegistered = false
        }
        if (noisyReceiverRegistered) {
            unregisterReceiver(noisyReceiver)
            noisyReceiverRegistered = false
        }
        controlExecutor.shutdownNow()
        pollExecutor.shutdownNow()
        mediaSession?.release()
        mediaSession = null
        exoPlayer?.release()
        exoPlayer = null
        stateMachine = null
        super.onDestroy()
    }

    private fun probeStatusFuture(machine: SpotifySoloistStateMachine): ListenableFuture<SessionResult> {
        if (!credentialStore.hasConfig()) {
            val updated = machine.probeStatus()
            return Futures.immediateFuture(
                SessionResult(SessionResult.RESULT_SUCCESS, updated.toBundle())
            )
        }
        val future = SettableFuture.create<SessionResult>()
        val alreadyRunning = pendingProbeFutures.isNotEmpty()
        pendingProbeFutures += future
        if (!alreadyRunning) {
            machine.probeStatus()
        }
        return future
    }

    private fun resolvePendingProbes(snapshot: SoloistPlaybackSnapshot) {
        if (pendingProbeFutures.isEmpty()) return
        val bundle = snapshot.toBundle()
        val pending = pendingProbeFutures.toList()
        pendingProbeFutures.clear()
        for (future in pending) {
            if (!future.isDone) {
                future.set(SessionResult(SessionResult.RESULT_SUCCESS, bundle))
            }
        }
    }

    private fun openLiveStream(
        config: SoloistStoredConfig,
        streamGen: Int,
        trackUri: String,
        title: String,
        artist: String
    ) {
        val player = exoPlayer ?: return
        val streamUrl = bridgeClient.buildStreamUrl(config, streamGen)
        val httpFactory =
            DefaultHttpDataSource.Factory()
                .setConnectTimeoutMs(STREAM_CONNECT_TIMEOUT_MS)
                .setReadTimeoutMs(STREAM_READ_TIMEOUT_MS)
                .setAllowCrossProtocolRedirects(false)
                .setDefaultRequestProperties(mapOf("Authorization" to "Bearer ${config.token}"))

        val mediaItem =
            MediaItem.Builder()
                .setMediaId(trackUri.ifBlank { "soloist_stream_$streamGen" })
                .setUri(streamUrl)
                .setMediaMetadata(
                    MediaMetadata.Builder()
                        .setTitle(title.ifBlank { "Spotify Soloist" })
                        .setArtist(artist)
                        .build()
                )
                .build()

        val mediaSource = ProgressiveMediaSource.Factory(httpFactory).createMediaSource(mediaItem)
        mutatePlayer {
            player.playWhenReady = false
            player.stop()
            player.clearMediaItems()
            player.setMediaSource(mediaSource)
            player.playWhenReady = true
            player.prepare()
        }
    }

    private fun stopLocalPlayer() {
        val player = exoPlayer ?: return
        mutatePlayer {
            player.playWhenReady = false
            player.stop()
            player.clearMediaItems()
        }
    }

    private fun onSnapshotUpdated(snapshot: SoloistPlaybackSnapshot) {
        publisher.update(
            if (!snapshot.active) null else WatchTrack(
                phase = when (snapshot.phase) {
                    SoloistPlaybackPhase.PLAYING -> WatchPhase.PLAYING
                    SoloistPlaybackPhase.PAUSED -> WatchPhase.PAUSED
                    else -> WatchPhase.WAITING
                },
                title = snapshot.title,
                artist = snapshot.artist,
                positionMs = snapshot.positionMs,
                durationMs = snapshot.durationMs
            )
        )
        mediaSession?.setSessionExtras(snapshot.toBundle())
        syncStatusPolling(snapshot.phase)
    }

    private fun syncStatusPolling(phase: SoloistPlaybackPhase?) {
        val shouldPoll =
            phase == SoloistPlaybackPhase.PLAYING || phase == SoloistPlaybackPhase.BUFFERING
        if (shouldPoll) {
            scheduleNextStatusPoll()
        } else {
            cancelStatusPolling()
        }
    }

    private fun scheduleNextStatusPoll() {
        if (statusPollScheduled) return
        statusPollScheduled = true
        mainHandler.postDelayed(statusPollRunnable, STATUS_POLL_INTERVAL_MS)
    }

    private fun cancelStatusPolling() {
        statusPollScheduled = false
        mainHandler.removeCallbacks(statusPollRunnable)
    }

    private fun hasAllowedMediaOutput(): Boolean =
        AudioOutputPolicy.hasAllowedOutput(this, audioManager)

    private inline fun mutatePlayer(block: () -> Unit) {
        internalMutation = true
        try {
            block()
        } finally {
            internalMutation = false
        }
    }

    private fun sanitizeSoloistError(error: Throwable): String {
        var cur: Throwable? = error
        var depth = 0
        while (cur != null && depth < 6) {
            when (cur) {
                is SoloistUnauthorizedException ->
                    return cur.message ?: "Bridge Token 校验失败，请重新配置"
                is SoloistBridgeHttpException ->
                    return cur.message ?: "云端 Soloist 请求失败（HTTP ${cur.statusCode}）"
                is HttpDataSource.InvalidResponseCodeException ->
                    return when (cur.responseCode) {
                        401, 403 -> "音频流鉴权失败（HTTP ${cur.responseCode}），请检查 Bridge Token"
                        503 -> "云端 Soloist 音频流暂不可用（HTTP 503），请确认服务器已完成配对"
                        else -> "云端音频流返回异常（HTTP ${cur.responseCode}）"
                    }
                is IllegalArgumentException ->
                    return cur.message ?: "参数格式无效"
                is IOException -> {
                    val msg = cur.message?.trim().orEmpty()
                    if (msg.contains("Soloist") || msg.contains("服务器") || msg.contains("证书") || msg.contains("域名")) {
                        return msg.take(180)
                    }
                }
            }
            cur = cur.cause
            depth += 1
        }
        val raw = error.message.orEmpty().trim()
        return when {
            raw.isBlank() -> "云端 Soloist 播放异常，请检查服务器状态或网络连接"
            error is PlaybackException -> "音频流播放失败（${error.errorCodeName}），请检查网络或重试"
            else -> raw.take(180)
        }
    }

    companion object {
        const val SESSION_ID = "spotfurry_soloist_playback"

        const val ACTION_SOLOIST_PLAY_QUEUE = "com.weifurry.spotfurry.soloist.PLAY_QUEUE"
        const val ACTION_SOLOIST_REPLAY = "com.weifurry.spotfurry.soloist.REPLAY"
        const val ACTION_SOLOIST_PAUSE = "com.weifurry.spotfurry.soloist.PAUSE"
        const val ACTION_SOLOIST_RESUME = "com.weifurry.spotfurry.soloist.RESUME"
        const val ACTION_SOLOIST_NEXT = "com.weifurry.spotfurry.soloist.NEXT"
        const val ACTION_SOLOIST_PREVIOUS = "com.weifurry.spotfurry.soloist.PREVIOUS"
        const val ACTION_SOLOIST_STOP = "com.weifurry.spotfurry.soloist.STOP"
        const val ACTION_SOLOIST_PROBE = "com.weifurry.spotfurry.soloist.PROBE"
        const val ACTION_SOLOIST_CLEAR_AUTH = "com.weifurry.spotfurry.soloist.CLEAR_AUTH"
        const val ACTION_SOLOIST_SYNC = "com.weifurry.spotfurry.soloist.SYNC"

        private const val STREAM_CONNECT_TIMEOUT_MS = 10_000
        private const val STREAM_READ_TIMEOUT_MS = 20_000
        private const val STATUS_POLL_INTERVAL_MS = 2_000L
        private const val MAX_CONSECUTIVE_POLL_FAILURES = 3

        private const val EXTRA_QUEUE_URIS = "sol_queue_uris"
        private const val EXTRA_QUEUE_TITLES = "sol_queue_titles"
        private const val EXTRA_QUEUE_ARTISTS = "sol_queue_artists"
        private const val EXTRA_START_INDEX = "sol_start_index"

        private const val KEY_PAIRED = "sol_paired"
        private const val KEY_PHASE = "sol_phase"
        private const val KEY_SERVER_URL = "sol_server_url"
        private const val KEY_DEVICE_NAME = "sol_device_name"
        private const val KEY_AUDIO_QUALITY = "sol_audio_quality"
        private const val KEY_TRACK_URI = "sol_track_uri"
        private const val KEY_TITLE = "sol_title"
        private const val KEY_ARTIST = "sol_artist"
        private const val KEY_POSITION_MS = "sol_pos_ms"
        private const val KEY_DURATION_MS = "sol_dur_ms"
        private const val KEY_DETAIL = "sol_detail"
        private const val KEY_QUEUE_INDEX = "sol_queue_index"
        private const val KEY_QUEUE_SIZE = "sol_queue_size"

        internal fun encodeQueueArgs(items: List<SoloistTrackItem>, startIndex: Int): Bundle =
            Bundle().apply {
                putStringArrayList(EXTRA_QUEUE_URIS, ArrayList(items.map { it.uri }))
                putStringArrayList(EXTRA_QUEUE_TITLES, ArrayList(items.map { it.title }))
                putStringArrayList(EXTRA_QUEUE_ARTISTS, ArrayList(items.map { it.artist }))
                putInt(EXTRA_START_INDEX, startIndex)
            }

        private fun decodeQueueArgs(args: Bundle): Pair<List<SoloistTrackItem>, Int> {
            val uris = args.getStringArrayList(EXTRA_QUEUE_URIS).orEmpty()
            val titles = args.getStringArrayList(EXTRA_QUEUE_TITLES).orEmpty()
            val artists = args.getStringArrayList(EXTRA_QUEUE_ARTISTS).orEmpty()
            val items =
                uris.indices.map { idx ->
                    SoloistTrackItem(
                        uri = uris[idx],
                        title = titles.getOrNull(idx).orEmpty(),
                        artist = artists.getOrNull(idx).orEmpty()
                    )
                }
            val startIndex = args.getInt(EXTRA_START_INDEX, 0)
            return items to startIndex
        }

        internal fun SoloistPlaybackSnapshot.toBundle(): Bundle =
            Bundle().apply {
                putBoolean(KEY_PAIRED, paired)
                putString(KEY_PHASE, phase.name)
                putString(KEY_SERVER_URL, serverUrl)
                putString(KEY_DEVICE_NAME, deviceName)
                putString(KEY_AUDIO_QUALITY, audioQuality)
                putString(KEY_TRACK_URI, trackUri)
                putString(KEY_TITLE, title)
                putString(KEY_ARTIST, artist)
                putLong(KEY_POSITION_MS, positionMs)
                putLong(KEY_DURATION_MS, durationMs)
                putString(KEY_DETAIL, detail)
                putInt(KEY_QUEUE_INDEX, queueIndex)
                putInt(KEY_QUEUE_SIZE, queueSize)
            }

        internal fun Bundle.toSoloistSnapshotOrNull(): SoloistPlaybackSnapshot? {
            val phaseName = getString(KEY_PHASE) ?: return null
            val phase =
                SoloistPlaybackPhase.entries.firstOrNull { it.name == phaseName }
                    ?: SoloistPlaybackPhase.IDLE
            return SoloistPlaybackSnapshot(
                paired = getBoolean(KEY_PAIRED, false),
                phase = phase,
                serverUrl = getString(KEY_SERVER_URL).orEmpty(),
                deviceName = getString(KEY_DEVICE_NAME).orEmpty(),
                audioQuality = getString(KEY_AUDIO_QUALITY).orEmpty(),
                trackUri = getString(KEY_TRACK_URI).orEmpty(),
                title = getString(KEY_TITLE).orEmpty(),
                artist = getString(KEY_ARTIST).orEmpty(),
                positionMs = getLong(KEY_POSITION_MS, 0L),
                durationMs = getLong(KEY_DURATION_MS, 0L),
                detail = getString(KEY_DETAIL).orEmpty(),
                queueIndex = getInt(KEY_QUEUE_INDEX, -1),
                queueSize = getInt(KEY_QUEUE_SIZE, 0)
            )
        }
    }
}

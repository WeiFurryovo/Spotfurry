package com.weifurry.spotfurry.spotifywidevine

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
import android.media.MediaDrm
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
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.Tracks
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.drm.DefaultDrmSessionManager
import androidx.media3.exoplayer.drm.FrameworkMediaDrm
import androidx.media3.exoplayer.hls.HlsMediaSource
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
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * Single-owner foreground Media3 [MediaSessionService] for Spotify Widevine playback
 * (Flutify-compatible Free & Premium pipeline using `sp_dc` web tokens + `HlsMediaSource`
 * + system Android `FrameworkMediaDrm` Widevine CDM).
 *
 * Completely independent from LocalAudioService (offline sample trial) and
 * SpotifyNativeAudioService (librespot).
 */
@OptIn(UnstableApi::class)
class SpotifyWidevineAudioService : MediaSessionService() {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val ioExecutor: ExecutorService =
        Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "spotfurry-widevine-io").apply { isDaemon = true }
        }

    private lateinit var audioManager: AudioManager
    private lateinit var credentialStore: WidevineCredentialStore
    private lateinit var webSessionClient: SpotifyWebSessionClient
    private lateinit var mediaClient: SpotifyWidevineMediaClient
    private lateinit var licenseClient: SpotifyWidevineLicenseClient
    private lateinit var dataSourceFactory: WidevineMediaDataSourceFactory

    private var exoPlayer: ExoPlayer? = null
    private var mediaSession: MediaSession? = null
    private var stateMachine: SpotifyWidevineStateMachine? = null
    private val publisher = watchPlayback.Publisher(
        WatchSource.WIDEVINE,
        stop = { stateMachine?.stop() },
        pause = { stateMachine?.pause() }
    )

    private var activeGeneration: Int = 0
    private var internalMutation: Boolean = false
    private var noisyReceiverRegistered: Boolean = false
    private var deviceCallbackRegistered: Boolean = false

    private val widevineSupported: Boolean by lazy {
        runCatching { MediaDrm.isCryptoSchemeSupported(C.WIDEVINE_UUID) }.getOrDefault(false)
    }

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
                    !hasSafeHeadphoneOutput()
                ) {
                    stateMachine?.onOutputDisconnected()
                }
            }
        }

    override fun onCreate() {
        super.onCreate()
        audioManager = getSystemService(AudioManager::class.java)
        credentialStore = WidevineCredentialStore(this)
        webSessionClient = SpotifyWebSessionClient(credentialStore)
        mediaClient = SpotifyWidevineMediaClient(webSessionClient)
        licenseClient = SpotifyWidevineLicenseClient(webSessionClient)
        dataSourceFactory = WidevineMediaDataSourceFactory()

        val drmCallback = SpotifyWidevineDrmCallback(licenseClient)
        val drmManager =
            DefaultDrmSessionManager.Builder()
                .setUuidAndExoMediaDrmProvider(C.WIDEVINE_UUID, FrameworkMediaDrm.DEFAULT_PROVIDER)
                .build(drmCallback)

        val audioAttributes =
            AudioAttributes.Builder()
                .setUsage(C.USAGE_MEDIA)
                .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
                .build()

        val player =
            ExoPlayer.Builder(this)
                .setMediaSourceFactory(
                    HlsMediaSource.Factory(dataSourceFactory)
                        .setDrmSessionManagerProvider { drmManager }
                )
                .setAudioAttributes(audioAttributes, /* handleAudioFocus= */ true)
                .setHandleAudioBecomingNoisy(true)
                .setWakeMode(C.WAKE_MODE_NETWORK)
                .build()
        exoPlayer = player

        val backend =
            object : WidevinePlaybackBackend {
                override fun hasSafeOutput(): Boolean = hasSafeHeadphoneOutput()

                override fun hasStoredCredentials(): Boolean = credentialStore.hasCredentials()

                override fun hasWidevineCdm(): Boolean = widevineSupported

                override fun startTrack(item: WidevineTrackItem, generation: Int) {
                    activeGeneration = generation
                    mutatePlayer {
                        player.playWhenReady = false
                        player.stop()
                        player.clearMediaItems()
                    }
                    ioExecutor.execute {
                        try {
                            val resolved = mediaClient.resolveTrack(item.uri)
                            val bitrateKbps = (resolved.bitrate / 1000).coerceAtLeast(1)
                            val summary = "${bitrateKbps}kbps MP4 · ${resolved.cdnUrls.size}个CDN"
                            mainHandler.post {
                                if (activeGeneration != generation) return@post
                                stateMachine?.onTrackResolved(
                                    gen = generation,
                                    durationMs = resolved.durationMs,
                                    streamSummary = summary
                                )
                                if (!widevineSupported) {
                                    // Never hand an encrypted Widevine stream to ExoPlayer on
                                    // devices lacking a Widevine CDM, or it would advance silently.
                                    dataSourceFactory.setActiveTrack(null)
                                    return@post
                                }
                                dataSourceFactory.setActiveTrack(resolved)
                                val mediaItem =
                                    MediaItem.Builder()
                                        .setMediaId(item.uri)
                                        .setUri(resolved.manifestUri)
                                        .setMimeType(MimeTypes.APPLICATION_M3U8)
                                        .setMediaMetadata(
                                            MediaMetadata.Builder()
                                                .setTitle(item.title)
                                                .setArtist(item.artist)
                                                .build()
                                        )
                                        .build()
                                mutatePlayer {
                                    player.stop()
                                    player.clearMediaItems()
                                    player.setMediaItem(mediaItem, 0L)
                                    player.playWhenReady = true
                                    player.prepare()
                                }
                            }
                        } catch (e: WidevineSessionExpiredException) {
                            runCatching { credentialStore.clear() }
                            mainHandler.post {
                                stateMachine?.onTrackResolveFailed(
                                    gen = generation,
                                    message = e.message ?: "sp_dc 已失效，请重新导入",
                                    sessionExpired = true
                                )
                            }
                        } catch (e: Exception) {
                            val msg = sanitizeWidevineError(e)
                            mainHandler.post {
                                stateMachine?.onTrackResolveFailed(gen = generation, message = msg)
                            }
                        }
                    }
                }

                override fun pausePlayer() {
                    mutatePlayer {
                        player.playWhenReady = false
                    }
                }

                override fun resumePlayer(): Boolean {
                    if (!hasSafeHeadphoneOutput() || !widevineSupported) return false
                    if (player.mediaItemCount == 0) return false
                    mutatePlayer {
                        player.playWhenReady = true
                    }
                    if (!player.playWhenReady ||
                        player.playbackSuppressionReason ==
                        Player.PLAYBACK_SUPPRESSION_REASON_TRANSIENT_AUDIO_FOCUS_LOSS
                    ) {
                        mutatePlayer { player.playWhenReady = false }
                        return false
                    }
                    return true
                }

                override fun stopAndRelease() {
                    activeGeneration += 1
                    dataSourceFactory.setActiveTrack(null)
                    mutatePlayer {
                        player.playWhenReady = false
                        player.stop()
                        player.clearMediaItems()
                    }
                    ServiceCompat.stopForeground(
                        this@SpotifyWidevineAudioService,
                        ServiceCompat.STOP_FOREGROUND_REMOVE
                    )
                    stopSelf()
                }

                override fun currentPositionMs(): Long = player.currentPosition.coerceAtLeast(0L)

                override fun durationMs(): Long {
                    val dur = player.duration
                    return if (dur == C.TIME_UNSET || dur < 0L) 0L else dur
                }
            }

        val machine = SpotifyWidevineStateMachine(backend = backend, onStateChanged = ::onSnapshotUpdated)
        stateMachine = machine

        player.addListener(
            object : Player.Listener {
                override fun onPlaybackStateChanged(playbackState: Int) {
                    if (internalMutation) return
                    val gen = activeGeneration
                    when (playbackState) {
                        Player.STATE_BUFFERING ->
                            machine.onPlayerBuffering(gen, player.currentPosition.coerceAtLeast(0L))
                        Player.STATE_READY -> {
                            val dur = player.duration.takeIf { it != C.TIME_UNSET && it > 0L } ?: 0L
                            if (player.isPlaying) {
                                machine.onPlayerPlaying(gen, player.currentPosition.coerceAtLeast(0L), dur)
                            } else if (player.playWhenReady &&
                                player.playbackSuppressionReason != Player.PLAYBACK_SUPPRESSION_REASON_NONE
                            ) {
                                machine.onPlayerBuffering(gen, player.currentPosition.coerceAtLeast(0L))
                            }
                        }
                        Player.STATE_ENDED -> machine.onPlayerEnded(gen)
                        else -> Unit
                    }
                }

                override fun onIsPlayingChanged(isPlaying: Boolean) {
                    if (internalMutation) return
                    val gen = activeGeneration
                    val pos = player.currentPosition.coerceAtLeast(0L)
                    val dur = player.duration.takeIf { it != C.TIME_UNSET && it > 0L } ?: 0L
                    if (isPlaying) {
                        machine.onPlayerPlaying(gen, pos, dur)
                    } else if (player.playbackState == Player.STATE_READY && !player.playWhenReady) {
                        machine.onPlayerPausedBySystem(gen, pos)
                    }
                }

                // Flutify safety net: if CDM exists but rejects this stream's DRM scheme,
                // ExoPlayer drops the audio track and advances silently. Detect and abort cleanly.
                override fun onTracksChanged(tracks: Tracks) {
                    if (internalMutation) return
                    val audioGroups = tracks.groups.filter { it.type == C.TRACK_TYPE_AUDIO }
                    if (audioGroups.isEmpty() || audioGroups.any { it.isSelected }) return
                    val anySupported =
                        audioGroups.any { group ->
                            (0 until group.length).any { group.isTrackSupported(it, true) }
                        }
                    if (anySupported) return
                    val drmUnsupported =
                        audioGroups.any { group ->
                            (0 until group.length).any {
                                group.getTrackSupport(it) == C.FORMAT_UNSUPPORTED_DRM
                            }
                        }
                    val reason =
                        if (drmUnsupported) {
                            "设备 Widevine CDM 无法解密此音轨（FORMAT_UNSUPPORTED_DRM）"
                        } else {
                            "当前设备缺少可解码该音频流的解码器"
                        }
                    val gen = activeGeneration
                    mutatePlayer {
                        player.playWhenReady = false
                        player.stop()
                        player.clearMediaItems()
                    }
                    machine.onPlayerError(gen, reason)
                }

                override fun onPlayerError(error: PlaybackException) {
                    if (internalMutation) return
                    val gen = activeGeneration
                    val expired = hasExpiredCause(error)
                    if (expired) {
                        runCatching { credentialStore.clear() }
                    }
                    val msg = sanitizeWidevineError(error)
                    mutatePlayer {
                        player.playWhenReady = false
                        player.stop()
                        player.clearMediaItems()
                    }
                    machine.onPlayerError(gen, msg, sessionExpired = expired)
                }
            }
        )

        val forwardingPlayer =
            object : ForwardingPlayer(player) {
                override fun play() {
                    val current = machine.snapshot
                    when (current.phase) {
                        WidevinePlaybackPhase.PAUSED -> machine.resume()
                        WidevinePlaybackPhase.IDLE,
                        WidevinePlaybackPhase.ENDED,
                        WidevinePlaybackPhase.ERROR -> machine.replayCurrent()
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
                .setSessionCommand(SessionCommand(ACTION_WIDEVINE_STOP, Bundle.EMPTY))
                .build()

        val customCommands =
            listOf(
                ACTION_WIDEVINE_PLAY_QUEUE,
                ACTION_WIDEVINE_REPLAY,
                ACTION_WIDEVINE_PAUSE,
                ACTION_WIDEVINE_RESUME,
                ACTION_WIDEVINE_NEXT,
                ACTION_WIDEVINE_PREVIOUS,
                ACTION_WIDEVINE_STOP,
                ACTION_WIDEVINE_IMPORT_SESSION,
                ACTION_WIDEVINE_PROBE_PROTOCOL,
                ACTION_WIDEVINE_CLEAR_AUTH,
                ACTION_WIDEVINE_SYNC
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
                                ACTION_WIDEVINE_IMPORT_SESSION -> importSessionAsync(args, machine)
                                ACTION_WIDEVINE_PROBE_PROTOCOL -> probeProtocolAsync(args, machine)
                                ACTION_WIDEVINE_PLAY_QUEUE -> {
                                    val (items, startIndex) = decodeQueueArgs(args)
                                    Futures.immediateFuture(
                                        SessionResult(
                                            SessionResult.RESULT_SUCCESS,
                                            machine.playQueue(items, startIndex).toBundle()
                                        )
                                    )
                                }
                                ACTION_WIDEVINE_REPLAY ->
                                    Futures.immediateFuture(
                                        SessionResult(
                                            SessionResult.RESULT_SUCCESS,
                                            machine.replayCurrent().toBundle()
                                        )
                                    )
                                ACTION_WIDEVINE_PAUSE ->
                                    Futures.immediateFuture(
                                        SessionResult(
                                            SessionResult.RESULT_SUCCESS,
                                            machine.pause().toBundle()
                                        )
                                    )
                                ACTION_WIDEVINE_RESUME ->
                                    Futures.immediateFuture(
                                        SessionResult(
                                            SessionResult.RESULT_SUCCESS,
                                            machine.resume().toBundle()
                                        )
                                    )
                                ACTION_WIDEVINE_NEXT ->
                                    Futures.immediateFuture(
                                        SessionResult(
                                            SessionResult.RESULT_SUCCESS,
                                            machine.skipNext().toBundle()
                                        )
                                    )
                                ACTION_WIDEVINE_PREVIOUS ->
                                    Futures.immediateFuture(
                                        SessionResult(
                                            SessionResult.RESULT_SUCCESS,
                                            machine.skipPrevious().toBundle()
                                        )
                                    )
                                ACTION_WIDEVINE_STOP ->
                                    Futures.immediateFuture(
                                        SessionResult(
                                            SessionResult.RESULT_SUCCESS,
                                            machine.stop().toBundle()
                                        )
                                    )
                                ACTION_WIDEVINE_CLEAR_AUTH -> {
                                    runCatching { credentialStore.clear() }
                                    Futures.immediateFuture(
                                        SessionResult(
                                            SessionResult.RESULT_SUCCESS,
                                            machine.clearCredentials().toBundle()
                                        )
                                    )
                                }
                                ACTION_WIDEVINE_SYNC ->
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
        if (current == null || current.phase != WidevinePlaybackPhase.PLAYING) {
            stateMachine?.stop()
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    override fun onDestroy() {
        publisher.close()
        if (deviceCallbackRegistered) {
            audioManager.unregisterAudioDeviceCallback(audioDeviceCallback)
            deviceCallbackRegistered = false
        }
        if (noisyReceiverRegistered) {
            unregisterReceiver(noisyReceiver)
            noisyReceiverRegistered = false
        }
        ioExecutor.shutdownNow()
        dataSourceFactory.setActiveTrack(null)
        mediaSession?.release()
        mediaSession = null
        exoPlayer?.release()
        exoPlayer = null
        stateMachine = null
        super.onDestroy()
    }

    private fun importSessionAsync(
        args: Bundle,
        machine: SpotifyWidevineStateMachine
    ): ListenableFuture<SessionResult> {
        val future = SettableFuture.create<SessionResult>()
        val spDcRaw = args.getString(EXTRA_SP_DC).orEmpty()
        val uaRaw = args.getString(EXTRA_USER_AGENT)
        ioExecutor.execute {
            try {
                webSessionClient.verifyAndSaveSession(spDcRaw, uaRaw)
                mainHandler.post {
                    val updated =
                        machine.onPairingSucceeded(
                            if (widevineSupported) {
                                "sp_dc 与 Web Token 校验通过，已就绪（系统支持 Widevine）"
                            } else {
                                "sp_dc 与 Web Token 校验通过（当前手表无 Widevine CDM，可测试协议取流）"
                            }
                        )
                    future.set(SessionResult(SessionResult.RESULT_SUCCESS, updated.toBundle()))
                }
            } catch (e: Exception) {
                val msg = sanitizeWidevineError(e)
                mainHandler.post {
                    val updated = machine.onPairingFailed(msg)
                    future.set(SessionResult(SessionResult.RESULT_SUCCESS, updated.toBundle()))
                }
            }
        }
        return future
    }

    private fun probeProtocolAsync(
        args: Bundle,
        machine: SpotifyWidevineStateMachine
    ): ListenableFuture<SessionResult> {
        val future = SettableFuture.create<SessionResult>()
        val targetUri =
            args.getString(EXTRA_PROBE_TRACK_URI)?.takeIf { it.isNotBlank() }
                ?: machine.snapshot.trackUri.takeIf { it.isNotBlank() }
                ?: DEFAULT_PROBE_TRACK_URI
        ioExecutor.execute {
            try {
                val resolved = mediaClient.resolveTrack(targetUri)
                val kbps = (resolved.bitrate / 1000).coerceAtLeast(1)
                val hasKeyLine = resolved.rewrittenM3u8.contains(WidevineHlsRewriter.WIDEVINE_KEYFORMAT_UUID)
                val msg =
                    buildString {
                        append("协议连通正常：")
                        append("${kbps}kbps CENC MP4 · ${resolved.cdnUrls.size}个CDN")
                        append(if (hasKeyLine) " · Widevine PSSH 就绪" else " · 清单已获取")
                        if (!widevineSupported) {
                            append("（当前设备无 Widevine CDM，无法在本地解密出声）")
                        }
                    }
                mainHandler.post {
                    val updated = machine.onPairingSucceeded(msg)
                    future.set(SessionResult(SessionResult.RESULT_SUCCESS, updated.toBundle()))
                }
            } catch (e: WidevineSessionExpiredException) {
                runCatching { credentialStore.clear() }
                mainHandler.post {
                    val updated = machine.onPairingFailed(e.message ?: "sp_dc 已失效，请重新导入")
                    future.set(SessionResult(SessionResult.RESULT_SUCCESS, updated.toBundle()))
                }
            } catch (e: Exception) {
                val msg = sanitizeWidevineError(e)
                mainHandler.post {
                    val updated = machine.onPairingFailed(msg)
                    future.set(SessionResult(SessionResult.RESULT_SUCCESS, updated.toBundle()))
                }
            }
        }
        return future
    }

    private fun onSnapshotUpdated(snapshot: WidevinePlaybackSnapshot) {
        publisher.update(
            if (!snapshot.active) null else WatchTrack(
                phase = when (snapshot.phase) {
                    WidevinePlaybackPhase.PLAYING -> WatchPhase.PLAYING
                    WidevinePlaybackPhase.PAUSED -> WatchPhase.PAUSED
                    else -> WatchPhase.WAITING
                },
                title = snapshot.title,
                artist = snapshot.artist,
                positionMs = snapshot.positionMs,
                durationMs = snapshot.durationMs
            )
        )
        mediaSession?.setSessionExtras(snapshot.toBundle())
    }

    private fun hasSafeHeadphoneOutput(): Boolean =
        AudioOutputPolicy.hasAllowedOutput(this, audioManager)

    private inline fun mutatePlayer(block: () -> Unit) {
        internalMutation = true
        try {
            block()
        } finally {
            internalMutation = false
        }
    }

    private fun hasExpiredCause(error: Throwable): Boolean {
        var cur: Throwable? = error
        var depth = 0
        while (cur != null && depth < 6) {
            if (cur is WidevineSessionExpiredException) return true
            cur = cur.cause
            depth += 1
        }
        return false
    }

    private fun sanitizeWidevineError(error: Throwable): String {
        var cur: Throwable? = error
        var depth = 0
        while (cur != null && depth < 6) {
            when (cur) {
                is WidevineSessionExpiredException -> return cur.message ?: "sp_dc 已失效，请重新导入"
                is WidevineLicenseHttpException -> return cur.message ?: "Spotify Widevine 授权失败"
                is WidevineWebTokenHttpException -> return cur.message ?: "获取网页令牌失败"
                is IllegalArgumentException -> return cur.message ?: "参数格式无效"
            }
            cur = cur.cause
            depth += 1
        }
        val raw = error.message.orEmpty().trim()
        return when {
            raw.isBlank() -> "Widevine 播放异常，请检查网络或重新导入 sp_dc"
            raw.contains("Widevine", ignoreCase = true) ||
                raw.contains("sp_dc", ignoreCase = true) ||
                raw.contains("HTTP", ignoreCase = true) ||
                raw.contains("CDN", ignoreCase = true) ||
                raw.contains("track-playback", ignoreCase = true) ||
                raw.contains("storage-resolve", ignoreCase = true) ||
                raw.contains("sneaktables", ignoreCase = true) -> raw.take(180)
            error is PlaybackException -> "播放失败（${error.errorCodeName}）：${raw.take(120)}"
            else -> raw.take(160)
        }
    }

    companion object {
        const val SESSION_ID = "spotfurry_widevine_playback"

        const val ACTION_WIDEVINE_PLAY_QUEUE = "com.weifurry.spotfurry.widevine.PLAY_QUEUE"
        const val ACTION_WIDEVINE_REPLAY = "com.weifurry.spotfurry.widevine.REPLAY"
        const val ACTION_WIDEVINE_PAUSE = "com.weifurry.spotfurry.widevine.PAUSE"
        const val ACTION_WIDEVINE_RESUME = "com.weifurry.spotfurry.widevine.RESUME"
        const val ACTION_WIDEVINE_NEXT = "com.weifurry.spotfurry.widevine.NEXT"
        const val ACTION_WIDEVINE_PREVIOUS = "com.weifurry.spotfurry.widevine.PREVIOUS"
        const val ACTION_WIDEVINE_STOP = "com.weifurry.spotfurry.widevine.STOP"
        const val ACTION_WIDEVINE_IMPORT_SESSION = "com.weifurry.spotfurry.widevine.IMPORT_SESSION"
        const val ACTION_WIDEVINE_PROBE_PROTOCOL = "com.weifurry.spotfurry.widevine.PROBE_PROTOCOL"
        const val ACTION_WIDEVINE_CLEAR_AUTH = "com.weifurry.spotfurry.widevine.CLEAR_AUTH"
        const val ACTION_WIDEVINE_SYNC = "com.weifurry.spotfurry.widevine.SYNC"

        const val EXTRA_SP_DC = "widevine_sp_dc"
        const val EXTRA_USER_AGENT = "widevine_user_agent"
        const val EXTRA_PROBE_TRACK_URI = "widevine_probe_track_uri"

        private const val DEFAULT_PROBE_TRACK_URI = "spotify:track:4cOdK2wGLETKBW3PvgPWqT"

        private const val EXTRA_QUEUE_URIS = "wv_queue_uris"
        private const val EXTRA_QUEUE_TITLES = "wv_queue_titles"
        private const val EXTRA_QUEUE_ARTISTS = "wv_queue_artists"
        private const val EXTRA_START_INDEX = "wv_start_index"

        private const val KEY_PAIRED = "wv_paired"
        private const val KEY_WV_SUPPORTED = "wv_supported"
        private const val KEY_PHASE = "wv_phase"
        private const val KEY_TRACK_URI = "wv_track_uri"
        private const val KEY_TITLE = "wv_title"
        private const val KEY_ARTIST = "wv_artist"
        private const val KEY_POSITION_MS = "wv_pos_ms"
        private const val KEY_DURATION_MS = "wv_dur_ms"
        private const val KEY_DETAIL = "wv_detail"
        private const val KEY_QUEUE_INDEX = "wv_queue_index"
        private const val KEY_QUEUE_SIZE = "wv_queue_size"

        internal fun encodeQueueArgs(items: List<WidevineTrackItem>, startIndex: Int): Bundle =
            Bundle().apply {
                putStringArrayList(EXTRA_QUEUE_URIS, ArrayList(items.map { it.uri }))
                putStringArrayList(EXTRA_QUEUE_TITLES, ArrayList(items.map { it.title }))
                putStringArrayList(EXTRA_QUEUE_ARTISTS, ArrayList(items.map { it.artist }))
                putInt(EXTRA_START_INDEX, startIndex)
            }

        private fun decodeQueueArgs(args: Bundle): Pair<List<WidevineTrackItem>, Int> {
            val uris = args.getStringArrayList(EXTRA_QUEUE_URIS).orEmpty()
            val titles = args.getStringArrayList(EXTRA_QUEUE_TITLES).orEmpty()
            val artists = args.getStringArrayList(EXTRA_QUEUE_ARTISTS).orEmpty()
            val items =
                uris.indices.map { idx ->
                    WidevineTrackItem(
                        uri = uris[idx],
                        title = titles.getOrNull(idx).orEmpty(),
                        artist = artists.getOrNull(idx).orEmpty()
                    )
                }
            val startIndex = args.getInt(EXTRA_START_INDEX, 0)
            return items to startIndex
        }

        internal fun WidevinePlaybackSnapshot.toBundle(): Bundle =
            Bundle().apply {
                putBoolean(KEY_PAIRED, paired)
                putBoolean(KEY_WV_SUPPORTED, widevineSupported)
                putString(KEY_PHASE, phase.name)
                putString(KEY_TRACK_URI, trackUri)
                putString(KEY_TITLE, title)
                putString(KEY_ARTIST, artist)
                putLong(KEY_POSITION_MS, positionMs)
                putLong(KEY_DURATION_MS, durationMs)
                putString(KEY_DETAIL, detail)
                putInt(KEY_QUEUE_INDEX, queueIndex)
                putInt(KEY_QUEUE_SIZE, queueSize)
            }

        internal fun Bundle.toWidevineSnapshotOrNull(): WidevinePlaybackSnapshot? {
            val phaseName = getString(KEY_PHASE) ?: return null
            val phase =
                WidevinePlaybackPhase.entries.firstOrNull { it.name == phaseName }
                    ?: WidevinePlaybackPhase.IDLE
            return WidevinePlaybackSnapshot(
                paired = getBoolean(KEY_PAIRED, false),
                widevineSupported = getBoolean(KEY_WV_SUPPORTED, false),
                phase = phase,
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

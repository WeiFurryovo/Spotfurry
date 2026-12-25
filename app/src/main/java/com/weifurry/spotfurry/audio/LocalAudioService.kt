package com.weifurry.spotfurry.audio

import com.weifurry.spotfurry.playback.WatchPhase
import com.weifurry.spotfurry.playback.WatchSource
import com.weifurry.spotfurry.playback.WatchTrack
import com.weifurry.spotfurry.playback.watchPlayback
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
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
import androidx.media3.common.Tracks
import com.weifurry.spotfurry.widevine.*
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.session.CommandButton
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionError
import androidx.media3.session.SessionResult
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import com.weifurry.spotfurry.R
import com.weifurry.spotfurry.presentation.MainActivity
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Single-owner foreground playback service for local audio samples, documents and Widevine test files.
 * Holds one [ExoPlayer] and one [MediaSession]; UI routes bind via MediaController
 * and never construct or restart players on lifecycle changes.
 */
@OptIn(UnstableApi::class)
class LocalAudioService : MediaSessionService() {
    private val mainHandler = Handler(Looper.getMainLooper())
    private lateinit var audioManager: AudioManager
    private lateinit var power: PowerManager
    private lateinit var renderers: TrialRenderers
    private val diagnostics = TrialDiagnostics { lastReport.value = it }
    private val checkRoute = Runnable {
        if (exoPlayer?.isPlaying == true) renderers.sampleOutput()
    }
    private var exoPlayer: ExoPlayer? = null
    private var mediaSession: MediaSession? = null
    private var engine: LocalTrialEngine? = null
    private var document: LocalDocument? = null
    private var protectedSource: WidevineMediaSource? = null
    private var sourceSerial = 0L
    private var drmFailure: WidevineStep? = null
    private fun newPublisher(source: WatchSource) = watchPlayback.Publisher(
        source,
        stop = { engine?.dispatch(TrialCommand.STOP) },
        pause = { engine?.dispatch(TrialCommand.PAUSE) }
    )

    private var publisher = newPublisher(WatchSource.SAMPLE)
    private var internalMutation = false
    private var pendingTimeout: Runnable? = null
    private var playbackReceiverRegistered = false
    private var deviceCallbackRegistered = false

    private val playbackReceiver =
        object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                when (intent?.action) {
                    AudioManager.ACTION_AUDIO_BECOMING_NOISY -> engine?.onOutputDisconnected()
                    Intent.ACTION_SCREEN_ON, Intent.ACTION_SCREEN_OFF -> {
                        val player = exoPlayer ?: return
                        if (engine?.snapshot?.phase == TrialPhase.PLAYING) {
                            diagnostics.sample(player.currentPosition, power.isInteractive)
                        }
                    }
                }
            }
        }

    private val audioDeviceCallback =
        object : AudioDeviceCallback() {
            override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>?) {
                if (AudioOutputPolicy.didExternalHeadphonesDisconnect(removedDevices, audioManager) ||
                    !hasAllowedMediaOutput()
                ) {
                    engine?.onOutputDisconnected()
                }
            }
        }

    override fun onCreate() {
        super.onCreate()
        audioManager = getSystemService(AudioManager::class.java)

        power = getSystemService(PowerManager::class.java)
        renderers = TrialRenderers(this, mainHandler) { type ->
            if (exoPlayer?.isPlaying == true) {
                diagnostics.onRoute(type)
                if (!isPlayableMediaOutputType(type, AudioOutputPolicy.isHeadphonesOnly(this))) {
                    engine?.onOutputDisconnected()
                }
            }
        }
        val audioAttributes =
            AudioAttributes.Builder()
                .setUsage(C.USAGE_MEDIA)
                .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
                .build()

        val player =
            ExoPlayer.Builder(this, renderers)
                .setAudioAttributes(audioAttributes, /* handleAudioFocus= */ true)
                .setHandleAudioBecomingNoisy(true)
                .setWakeMode(C.WAKE_MODE_LOCAL)
                .build()
        player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
            .setTrackTypeDisabled(C.TRACK_TYPE_VIDEO, true).build()
        exoPlayer = player
        player.addAnalyticsListener(object : AnalyticsListener {
            override fun onAudioPositionAdvancing(eventTime: AnalyticsListener.EventTime, playoutStartSystemTimeMs: Long) {
                mainHandler.post(checkRoute)
            }
        })

        val backend =
            object : LocalTrialBackend {
                override fun hasSafeOutput(): Boolean = hasAllowedMediaOutput()

                override fun preparationTimeout(defaultMs: Long) = if (protectedSource != null) 30_000L else defaultMs

                override fun prepareAndPlay(index: Int) {
                    mutatePlayer {
                        player.playWhenReady = false
                        player.stop()
                        player.clearMediaItems()
                        val source = protectedSource
                        if (source != null) {
                            val media = source.create(this@LocalAudioService, mainHandler) {
                                if (protectedSource === source && player.currentMediaItem?.mediaId == source.mediaId) {
                                    source.gate.onLicense()
                                    startIfLicensed(source)
                                }
                            }
                            player.setMediaSource(media)
                            player.prepare()
                        } else {
                            player.setMediaItem(buildLocalMediaItem(index))
                            player.prepare()
                            player.playWhenReady = true
                        }
                    }
                }

                override fun pause() {
                    mutatePlayer {
                        player.playWhenReady = false
                    }
                }

                override fun resume(): ResumeOutcome {
                    val source = protectedSource
                    if (source != null) {
                        if (player.currentMediaItem?.mediaId != source.mediaId || player.playbackState == Player.STATE_IDLE) {
                            engine?.onPlayerError()
                            return ResumeOutcome.STAY_PAUSED
                        }
                        if (!source.gate.requestResume()) return ResumeOutcome.PREPARING
                    }
                    var rePreparing = false
                    mutatePlayer {
                        if (source == null && (player.playbackState == Player.STATE_IDLE || player.mediaItemCount == 0)) {
                            val idx = engine?.snapshot?.index ?: 0
                            player.setMediaItem(buildLocalMediaItem(idx))
                            player.prepare()
                            rePreparing = true
                        }
                        player.playWhenReady = true
                    }
                    if (!player.playWhenReady ||
                        player.playbackSuppressionReason == Player.PLAYBACK_SUPPRESSION_REASON_TRANSIENT_AUDIO_FOCUS_LOSS
                    ) {
                        mutatePlayer { player.playWhenReady = false }
                        return ResumeOutcome.STAY_PAUSED
                    }
                    return if (rePreparing || !player.isPlaying) {
                        ResumeOutcome.PREPARING
                    } else {
                        ResumeOutcome.PLAYING
                    }
                }

                override fun stopAndReleaseSession() {
                    protectedSource?.close()
                    diagnostics.discontinuity(currentPositionMs())
                    mainHandler.removeCallbacks(checkRoute)
                    renderers.detach()
                    mutatePlayer {
                        player.playWhenReady = false
                        player.stop()
                        player.clearMediaItems()
                    }
                    ServiceCompat.stopForeground(this@LocalAudioService, ServiceCompat.STOP_FOREGROUND_REMOVE)
                    stopSelf()
                }

                override fun currentPositionMs(): Long = player.currentPosition.coerceAtLeast(0L)

                override fun durationMs(): Long {
                    val duration = player.duration
                    return if (duration == C.TIME_UNSET || duration < 0L) 0L else duration
                }
            }

        val timer =
            object : LocalTrialTimer {
                override fun schedule(delayMs: Long, token: Int) {
                    cancel()
                    val task = Runnable {
                        pendingTimeout = null
                        engine?.onTimeout(token)
                    }
                    pendingTimeout = task
                    mainHandler.postDelayed(task, delayMs)
                }

                override fun cancel() {
                    pendingTimeout?.let(mainHandler::removeCallbacks)
                    pendingTimeout = null
                }
            }

        val coordinator =
            LocalTrialEngine(
                backend = backend,
                timer = timer,
                onSnapshotChanged = ::publishSnapshot
            )
        engine = coordinator

        player.addListener(
            object : Player.Listener {
                override fun onPositionDiscontinuity(oldPosition: Player.PositionInfo, newPosition: Player.PositionInfo, reason: Int) {
                    if (!internalMutation) {
                        diagnostics.discontinuity(oldPosition.positionMs, newPosition.positionMs)
                    }
                }

                override fun onTracksChanged(tracks: Tracks) {
                    val source = protectedSource ?: return
                    if (tracks.isEmpty || internalMutation || player.currentMediaItem?.mediaId != source.mediaId ||
                        tracks != player.currentTracks || !coordinator.snapshot.active
                    ) return
                    if (!tracks.hasWidevineAudio()) {
                        drmFailure = WidevineStep.FORMAT
                        coordinator.onPlayerError()
                        return
                    }
                    source.gate.onProtectedAudio()
                    startIfLicensed(source)
                }

                override fun onIsPlayingChanged(isPlaying: Boolean) {
                    if (internalMutation) return
                    if (isPlaying && player.isPlaying) {
                        if (!coordinator.snapshot.active) {
                            mutatePlayer { player.playWhenReady = false }
                            return
                        }
                        coordinator.onPlaybackReady(isPlaying = true)
                    }
                }

                override fun onPlaybackStateChanged(playbackState: Int) {
                    if (player.playbackState != playbackState) return
                    when (playbackState) {
                        Player.STATE_READY -> {
                            if (!internalMutation && player.isPlaying) {
                                coordinator.onPlaybackReady(isPlaying = true)
                            }
                        }
                        Player.STATE_ENDED -> {
                            if (!internalMutation) coordinator.onTrackEnded()
                        }
                        Player.STATE_IDLE -> {
                            if (!internalMutation && coordinator.snapshot.active) {
                                val error = player.playerError
                                if (error != null) {
                                    if (protectedSource != null) drmFailure = widevineFailure(error.errorCode)
                                    coordinator.onPlayerError()
                                } else coordinator.onExternalStop()
                            }
                        }
                        else -> Unit
                    }
                }

                override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                    if (player.playWhenReady != playWhenReady) return
                    if (!playWhenReady) {
                        when (reason) {
                            Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_BECOMING_NOISY ->
                                coordinator.onOutputDisconnected()
                            Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_FOCUS_LOSS ->
                                coordinator.onAudioFocusLost()
                            Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST,
                            Player.PLAY_WHEN_READY_CHANGE_REASON_REMOTE ->
                                if (!internalMutation) coordinator.onExternalPause()
                            else -> Unit
                        }
                    } else if (!internalMutation && player.isPlaying) {
                        coordinator.onPlaybackReady(isPlaying = true)
                    }
                }

                override fun onPlaybackSuppressionReasonChanged(playbackSuppressionReason: Int) {
                    if (playbackSuppressionReason == Player.PLAYBACK_SUPPRESSION_REASON_TRANSIENT_AUDIO_FOCUS_LOSS) {
                        // Explicitly pause so playback does not auto-resume unexpectedly when focus returns.
                        coordinator.onAudioFocusLost()
                    }
                }

                override fun onPlayerError(error: PlaybackException) {
                    if (internalMutation || player.playerError !== error) return
                    if (protectedSource != null) drmFailure = widevineFailure(error.errorCode)
                    coordinator.onPlayerError()
                }
            }
        )

        val controlledPlayer = TrialForwardingPlayer(player, coordinator) { document == null }
        val stopButton =
            CommandButton.Builder(CommandButton.ICON_STOP)
                .setDisplayName("停止")
                .setSessionCommand(SessionCommand(ACTION_TRIAL_STOP, Bundle.EMPTY))
                .build()

        val launchIntent =
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
        val sessionActivity =
            PendingIntent.getActivity(
                this,
                0,
                launchIntent,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )

        val session =
            MediaSession.Builder(this, controlledPlayer)
                .setId(SESSION_ID)
                .setSessionActivity(sessionActivity)
                .setMediaButtonPreferences(listOf(stopButton))
                .setCallback(
                    object : MediaSession.Callback {
                        override fun onConnect(
                            session: MediaSession,
                            controller: MediaSession.ControllerInfo
                        ): MediaSession.ConnectionResult {
                            val builder =
                                MediaSession.ConnectionResult.DEFAULT_SESSION_COMMANDS
                                    .buildUpon()
                                    .add(SessionCommand(ACTION_TRIAL_STOP, Bundle.EMPTY))
                            if (controller.packageName == packageName) {
                                builder
                                    .add(SessionCommand(ACTION_TRIAL_START, Bundle.EMPTY))
                                    .add(SessionCommand(ACTION_DOCUMENT_START, Bundle.EMPTY))
                                    .add(SessionCommand(ACTION_WIDEVINE_START, Bundle.EMPTY))
                                    .add(SessionCommand(ACTION_TRIAL_PAUSE, Bundle.EMPTY))
                                    .add(SessionCommand(ACTION_TRIAL_RESUME, Bundle.EMPTY))
                                    .add(SessionCommand(ACTION_TRIAL_OTHER, Bundle.EMPTY))
                                    .add(SessionCommand(ACTION_TRIAL_SYNC, Bundle.EMPTY))
                            }
                            return MediaSession.ConnectionResult.AcceptedResultBuilder(session, controller)
                                .setAvailableSessionCommands(builder.build())
                                .build()
                        }

                        override fun onCustomCommand(
                            session: MediaSession,
                            controller: MediaSession.ControllerInfo,
                            customCommand: SessionCommand,
                            args: Bundle
                        ): ListenableFuture<SessionResult> {
                            val action = customCommand.customAction
                            if (action != ACTION_TRIAL_STOP &&
                                (controller.packageName != packageName || controller.uid != applicationInfo.uid)
                            ) {
                                return Futures.immediateFuture(
                                    SessionResult(SessionError.ERROR_PERMISSION_DENIED)
                                )
                            }
                            if (action == ACTION_DOCUMENT_START || action == ACTION_TRIAL_START || action == ACTION_WIDEVINE_START) {
                                if (!coordinator.snapshot.allows(TrialCommand.START)) {
                                    return Futures.immediateFuture(SessionResult(SessionError.ERROR_INVALID_STATE))
                                }
                                val file = if (action != ACTION_TRIAL_START) {
                                    LocalDocument.selected(args.getString(EXTRA_DOCUMENT), args.getString(EXTRA_TITLE))
                                        ?: return Futures.immediateFuture(SessionResult(SessionError.ERROR_BAD_VALUE))
                                } else null
                                val input = if (action == ACTION_WIDEVINE_START) {
                                    WidevineInput.selected(file, args.getString(EXTRA_LICENSE_SERVER))
                                        ?: return Futures.immediateFuture(SessionResult(SessionError.ERROR_BAD_VALUE))
                                } else null
                                document = file
                                protectedSource = input?.let { WidevineMediaSource(it, "widevine-${++sourceSerial}") }
                                drmFailure = null
                                if (input != null) lastWidevineStep.value = WidevineStep.READING
                                publisher.close()
                                publisher = newPublisher(when {
                                    input != null -> WatchSource.WIDEVINE
                                    file != null -> WatchSource.DOCUMENT
                                    else -> WatchSource.SAMPLE
                                })
                            }
                            val updated =
                                when (action) {
                                    ACTION_WIDEVINE_START, ACTION_DOCUMENT_START, ACTION_TRIAL_START -> coordinator.dispatch(TrialCommand.START)
                                    ACTION_TRIAL_PAUSE -> coordinator.dispatch(TrialCommand.PAUSE)
                                    ACTION_TRIAL_RESUME -> coordinator.dispatch(TrialCommand.RESUME)
                                    ACTION_TRIAL_OTHER -> if (document == null) coordinator.dispatch(TrialCommand.OTHER) else coordinator.snapshot
                                    ACTION_TRIAL_STOP -> coordinator.dispatch(TrialCommand.STOP)
                                    ACTION_TRIAL_SYNC -> coordinator.syncPosition()
                                    else -> return Futures.immediateFuture(
                                        SessionResult(SessionError.ERROR_NOT_SUPPORTED)
                                    )
                                }
                            return Futures.immediateFuture(
                                SessionResult(SessionResult.RESULT_SUCCESS, updated.toBundle())
                            )
                        }
                    }
                )
                .build()
        mediaSession = session
        publishSnapshot(coordinator.snapshot)

        ContextCompat.registerReceiver(
            this,
            playbackReceiver,
            IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY).apply {
                addAction(Intent.ACTION_SCREEN_ON)
                addAction(Intent.ACTION_SCREEN_OFF)
            },
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
        playbackReceiverRegistered = true

        audioManager.registerAudioDeviceCallback(audioDeviceCallback, mainHandler)
        deviceCallbackRegistered = true
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? =
        mediaSession

    override fun onTaskRemoved(rootIntent: Intent?) {
        val current = engine?.snapshot
        if (current == null || current.phase != TrialPhase.PLAYING) {
            engine?.release()
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    override fun onDestroy() {
        publisher.close()
        pendingTimeout?.let(mainHandler::removeCallbacks)
        pendingTimeout = null

        if (deviceCallbackRegistered) {
            audioManager.unregisterAudioDeviceCallback(audioDeviceCallback)
            deviceCallbackRegistered = false
        }
        if (playbackReceiverRegistered) {
            unregisterReceiver(playbackReceiver)
            playbackReceiverRegistered = false
        }

        engine?.release()
        engine = null
        mainHandler.removeCallbacks(checkRoute)
        renderers.detach()

        mediaSession?.release()
        mediaSession = null

        exoPlayer?.release()
        exoPlayer = null

        super.onDestroy()
    }

    private fun startIfLicensed(source: WidevineMediaSource) {
        val player = exoPlayer ?: return
        val owner = engine ?: return
        if (protectedSource !== source || player.currentMediaItem?.mediaId != source.mediaId ||
            owner.snapshot.phase != TrialPhase.PREPARING
        ) return
        if (!hasAllowedMediaOutput()) {
            owner.onOutputDisconnected()
            return
        }
        lastWidevineStep.value = source.gate.pendingStep
        if (source.gate.takeStart(owner.snapshot.phase, safeOutput = true)) {
            try {
                player.play()
                if (!player.playWhenReady) owner.onAudioFocusLost()
            } catch (_: Exception) {
                owner.onPlayerError()
            }
        }
    }

    private fun hasAllowedMediaOutput(): Boolean =
        AudioOutputPolicy.hasAllowedOutput(this, audioManager)

    private fun buildLocalMediaItem(index: Int): MediaItem {
        document?.let { file ->
            val metadata = MediaMetadata.Builder().setTitle(file.title).setArtist("本地文件").setIsPlayable(true).build()
            return MediaItem.Builder().setMediaId("user-document").setUri(Uri.parse(file.location))
                .setMediaMetadata(metadata).build()
        }
        val safeIndex = index.coerceIn(SAMPLE_RAW_RESOURCES.indices)
        val rawResId = SAMPLE_RAW_RESOURCES[safeIndex]
        val uri =
            Uri.Builder()
                .scheme(ContentResolver.SCHEME_ANDROID_RESOURCE)
                .authority(packageName)
                .appendPath(rawResId.toString())
                .build()
        val metadata =
            MediaMetadata.Builder()
                .setTitle(TrialSnapshot.trackTitles[safeIndex])
                .setArtist("Spotfurry 本地样音")
                .setSubtitle("离线试听 · 非 Spotify")
                .setIsPlayable(true)
                .build()
        return MediaItem.Builder()
            .setMediaId("local-trial-$safeIndex")
            .setUri(uri)
            .setMediaMetadata(metadata)
            .build()
    }

    private fun publishSnapshot(snapshot: TrialSnapshot) {
        if (snapshot.phase == TrialPhase.PREPARING) {
            // The engine publishes PREPARING before replacing the previous item.
            diagnostics.discontinuity(exoPlayer?.currentPosition ?: 0L)
            renderers.detach()
        }
        protectedSource?.let { source ->
            lastWidevineStep.value = when (snapshot.phase) {
                TrialPhase.PREPARING -> source.gate.pendingStep
                TrialPhase.PLAYING -> WidevineStep.PLAYING
                TrialPhase.PAUSED -> WidevineStep.PAUSED
                TrialPhase.HEADPHONES -> WidevineStep.OUTPUT
                TrialPhase.ENDED -> WidevineStep.ENDED
                TrialPhase.FAILED -> drmFailure ?: WidevineStep.FAILED
                TrialPhase.TIMEOUT -> WidevineStep.TIMEOUT
                else -> WidevineStep.STOPPED
            }
        }
        diagnostics.onSnapshot(snapshot, power.isInteractive)
        mainHandler.removeCallbacks(checkRoute)
        if (snapshot.phase == TrialPhase.PLAYING) {
            // A resumed AudioTrack can be reused without another initialization callback.
            mainHandler.postDelayed(checkRoute, 350L)
        }
        publisher.update(
            if (!snapshot.active) null else WatchTrack(
                phase = when (snapshot.phase) {
                    TrialPhase.PLAYING -> WatchPhase.PLAYING
                    TrialPhase.PAUSED -> WatchPhase.PAUSED
                    else -> WatchPhase.WAITING
                },
                title = document?.title ?: snapshot.title,
                artist = when {
                    protectedSource != null -> WatchSource.WIDEVINE.label
                    document != null -> WatchSource.DOCUMENT.label
                    else -> "内置离线样音"
                },
                positionMs = snapshot.positionMs,
                durationMs = snapshot.durationMs
            )
        )
        mediaSession?.setSessionExtras(snapshot.toBundle())
        if (!snapshot.active) {
            protectedSource = null
            document = null
        }
    }

    private inline fun mutatePlayer(block: () -> Unit) {
        val prev = internalMutation
        internalMutation = true
        try {
            block()
        } finally {
            internalMutation = prev
        }
    }

    private class TrialForwardingPlayer(
        player: Player,
        private val engine: LocalTrialEngine,
        private val isSample: () -> Boolean
    ) : ForwardingPlayer(player) {
        override fun getAvailableCommands(): Player.Commands {
            val builder =
                super.getAvailableCommands()
                    .buildUpon()
                    .remove(Player.COMMAND_SET_MEDIA_ITEM)
                    .remove(Player.COMMAND_CHANGE_MEDIA_ITEMS)
                    .add(Player.COMMAND_PLAY_PAUSE)
                    .add(Player.COMMAND_STOP)
                    .add(Player.COMMAND_GET_CURRENT_MEDIA_ITEM)
                    .add(Player.COMMAND_GET_METADATA)
                    .add(Player.COMMAND_GET_TIMELINE)
            if (isSample() && engine.snapshot.allows(TrialCommand.OTHER)) {
                builder
                    .add(Player.COMMAND_SEEK_TO_NEXT)
                    .add(Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM)
                    .add(Player.COMMAND_SEEK_TO_PREVIOUS)
                    .add(Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM)
            } else {
                builder
                    .remove(Player.COMMAND_SEEK_TO_NEXT)
                    .remove(Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM)
                    .remove(Player.COMMAND_SEEK_TO_PREVIOUS)
                    .remove(Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM)
            }
            return builder.build()
        }

        override fun isCommandAvailable(command: Int): Boolean =
            availableCommands.contains(command)

        override fun hasNextMediaItem(): Boolean = isSample() && engine.snapshot.allows(TrialCommand.OTHER)

        override fun hasPreviousMediaItem(): Boolean = isSample() && engine.snapshot.allows(TrialCommand.OTHER)

        override fun play() {
            // Only allow external media controls to resume an active paused session;
            // starting from IDLE/STOPPED/ENDED requires an explicit tap in LocalAudioRoute.
            if (engine.snapshot.phase == TrialPhase.PAUSED) {
                engine.dispatch(TrialCommand.RESUME)
            }
        }

        override fun pause() {
            engine.dispatch(TrialCommand.PAUSE)
        }

        override fun setPlayWhenReady(playWhenReady: Boolean) {
            if (playWhenReady) play() else pause()
        }

        override fun stop() {
            engine.dispatch(TrialCommand.STOP)
        }

        override fun seekToNext() {
            if (isSample()) engine.dispatch(TrialCommand.OTHER)
        }

        override fun seekToNextMediaItem() {
            if (isSample()) engine.dispatch(TrialCommand.OTHER)
        }

        override fun seekToPrevious() {
            if (isSample()) engine.dispatch(TrialCommand.OTHER)
        }

        override fun seekToPreviousMediaItem() {
            if (isSample()) engine.dispatch(TrialCommand.OTHER)
        }
    }

    internal companion object {
        private val lastReport = MutableStateFlow<TrialReport?>(null)
        val trialReport = lastReport.asStateFlow()
        private const val SESSION_ID = "spotfurry_local_audio_trial"
        private val SAMPLE_RAW_RESOURCES = listOf(R.raw.local_morning, R.raw.local_night)

        private val lastWidevineStep = MutableStateFlow<WidevineStep?>(null)
        val widevineStep = lastWidevineStep.asStateFlow()
        const val ACTION_WIDEVINE_START = "com.weifurry.spotfurry.audio.WIDEVINE_START"
        const val EXTRA_LICENSE_SERVER = "license_server"
        const val ACTION_DOCUMENT_START = "com.weifurry.spotfurry.audio.DOCUMENT_START"
        const val EXTRA_DOCUMENT = "document"
        const val EXTRA_TITLE = "title"
        const val ACTION_TRIAL_START = "com.weifurry.spotfurry.audio.TRIAL_START"
        const val ACTION_TRIAL_PAUSE = "com.weifurry.spotfurry.audio.TRIAL_PAUSE"
        const val ACTION_TRIAL_RESUME = "com.weifurry.spotfurry.audio.TRIAL_RESUME"
        const val ACTION_TRIAL_OTHER = "com.weifurry.spotfurry.audio.TRIAL_OTHER"
        const val ACTION_TRIAL_STOP = "com.weifurry.spotfurry.audio.TRIAL_STOP"
        const val ACTION_TRIAL_SYNC = "com.weifurry.spotfurry.audio.TRIAL_SYNC"

        private const val EXTRA_PHASE = "trial_phase"
        private const val EXTRA_INDEX = "trial_index"
        private const val EXTRA_POSITION_MS = "trial_position_ms"
        private const val EXTRA_DURATION_MS = "trial_duration_ms"

        fun TrialSnapshot.toBundle(): Bundle =
            Bundle().apply {
                putString(EXTRA_PHASE, phase.name)
                putInt(EXTRA_INDEX, index)
                putLong(EXTRA_POSITION_MS, positionMs)
                putLong(EXTRA_DURATION_MS, durationMs)
            }

        fun Bundle.toTrialSnapshotOrNull(): TrialSnapshot? {
            val phaseName = getString(EXTRA_PHASE) ?: return null
            val phase = TrialPhase.entries.firstOrNull { it.name == phaseName } ?: return null
            return TrialSnapshot.sample(
                phase = phase,
                index = getInt(EXTRA_INDEX, 0),
                position = getLong(EXTRA_POSITION_MS, 0L),
                duration = getLong(EXTRA_DURATION_MS, 0L)
            )
        }

        fun commandAction(command: TrialCommand): String =
            when (command) {
                TrialCommand.START -> ACTION_TRIAL_START
                TrialCommand.PAUSE -> ACTION_TRIAL_PAUSE
                TrialCommand.RESUME -> ACTION_TRIAL_RESUME
                TrialCommand.OTHER -> ACTION_TRIAL_OTHER
                TrialCommand.STOP -> ACTION_TRIAL_STOP
            }
    }
}

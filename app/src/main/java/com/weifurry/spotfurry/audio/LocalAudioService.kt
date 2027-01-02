package com.weifurry.spotfurry.audio

import com.weifurry.spotfurry.connect.DesktopConnectTransport
import com.weifurry.spotfurry.connect.WatchConnectService
import com.weifurry.spotfurry.playback.WatchPhase
import com.weifurry.spotfurry.playback.WatchSource
import com.weifurry.spotfurry.playback.WatchTrack
import com.weifurry.spotfurry.playback.watchPlayback
import com.weifurry.spotfurry.playback.watchSleepTimer
import com.weifurry.spotfurry.wear.SpotfurryWearSync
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
import androidx.media3.common.MimeTypes
import androidx.media3.common.Timeline
import com.weifurry.spotfurry.playplay.AndroidPlayPlayDesktopStore
import com.weifurry.spotfurry.playplay.PlayPlayDesktopClient
import com.weifurry.spotfurry.playplay.PlayPlayMediaSource
import com.weifurry.spotfurry.playplay.PlayPlayNative
import com.weifurry.spotfurry.playplay.PlayPlayPreferences
import com.weifurry.spotfurry.playplay.PlayPlayTrackRequest
import com.weifurry.spotfurry.stream.*
import com.weifurry.spotfurry.widevine.*
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.preload.DefaultPreloadManager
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
 * Single-owner foreground playback service for samples, documents, online and protected streams.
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
    private val loadControl = ContinuationLoadControl()
    private var ahead: ContinuationPreparer? = null
    private var adopted: PreparedItem? = null
    private val checkRoute = Runnable {
        if (exoPlayer?.isPlaying == true) renderers.sampleOutput()
    }
    private val normalizationListener: () -> Unit = {
        mainHandler.post { applyPlaybackVolume(sessionSource) }
    }
    private var exoPlayer: ExoPlayer? = null
    private var mediaSession: MediaSession? = null
    private var engine: LocalTrialEngine? = null
    private var document: LocalDocument? = null
    private var sessionSource: SessionMediaSource? = null
    private val online get() = sessionSource as? OnlineMediaSource
    private val playplay get() = sessionSource as? PlayPlayMediaSource
    private val playPlayClient by lazy { PlayPlayDesktopClient(AndroidPlayPlayDesktopStore(this)) }
    private var monitor: StreamMonitor? = null
    private var streamFailure: StreamIssue? = null
    private val verifyOutput = object : Runnable {
        override fun run() {
            val player = exoPlayer ?: return
            val source = online ?: return
            val current = monitor ?: return
            if (player.currentMediaItem?.mediaId != source.mediaId || !player.isPlaying ||
                engine?.snapshot?.phase != TrialPhase.PLAYING
            ) return
            if (current.sampleHead(renderers.playbackHead())) {
                streamFailure = StreamIssue.NO_OUTPUT
                engine?.onPlayerError()
            } else if (current.report.stage == StreamStage.VERIFYING) mainHandler.postDelayed(this, 1_500)
        }
    }
    private var sourceSerial = 0L
    // Only a process-local correlation number and a numeric Media3 error, never a track or account.
    private var startAttempt = 0L
    private var playerErrorCode: Int? = null
    private var drmFailure: WidevineStep? = null
    private fun newPublisher(source: WatchSource) = watchPlayback.Publisher(
        source,
        stop = { engine?.dispatch(TrialCommand.STOP) },
        pause = { engine?.dispatch(TrialCommand.PAUSE) },
        resume = { engine?.dispatch(TrialCommand.RESUME) }
    )

    private var publisher = newPublisher(WatchSource.SAMPLE)
    private var lastWearSyncKey: String? = null
    private var receiver: WatchConnectService? = null
    // Preserve the running foreground service during a synchronous, validated replacement.
    private var replacing = false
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
        setMediaNotificationProvider(WearMediaNotificationProvider(this))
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

        // Build with the same renderers, playback looper and allocator as the one-item preparer.
        val preload = DefaultPreloadManager.Builder(this) { _: Int ->
            DefaultPreloadManager.PreloadStatus.specifiedRangeLoaded(1_500L)
        }.setRenderersFactory(renderers).setLoadControl(loadControl)
        val player = preload.buildExoPlayer(
            ExoPlayer.Builder(this, renderers)
                .setAudioAttributes(audioAttributes, /* handleAudioFocus= */ true)
                .setHandleAudioBecomingNoisy(true)
                .setWakeMode(C.WAKE_MODE_LOCAL)
        )
        player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
            .setTrackTypeDisabled(C.TRACK_TYPE_VIDEO, true).build()
        val localTracks = player.trackSelectionParameters
        val networkTracks = localTracks.buildUpon()
            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
            .setPreferredAudioMimeType(MimeTypes.AUDIO_AAC)
            .setMaxAudioChannelCount(2).setMaxAudioBitrate(256_000).build()
        exoPlayer = player
        PlayPlayPreferences.sync(this)
        PlayPlayPreferences.addVolumeListener(normalizationListener)
        player.addAnalyticsListener(object : AnalyticsListener {
            override fun onAudioPositionAdvancing(eventTime: AnalyticsListener.EventTime, playoutStartSystemTimeMs: Long) {
                mainHandler.post(checkRoute)
                val source = sessionSource ?: return
                if (eventTime.windowIndex !in 0 until eventTime.timeline.windowCount) return
                val id = eventTime.timeline.getWindow(eventTime.windowIndex, Timeline.Window()).mediaItem.mediaId
                if (id == source.mediaId && player.currentMediaItem?.mediaId == id && player.isPlaying) {
                    continuationProbe.advancing(startAttempt)
                    monitor?.advancing()
                    mainHandler.removeCallbacks(verifyOutput)
                }
            }
        })

        val backend =
            object : LocalTrialBackend {
                override fun hasSafeOutput(): Boolean = hasAllowedMediaOutput()

                override fun preparationTimeout(defaultMs: Long) = if (sessionSource != null) 30_000L else defaultMs

                override fun prepareAndPlay(index: Int) {
                    mutatePlayer {
                        // A validated queue replacement has already stopped and cleared the previous item.
                        player.playWhenReady = false
                        if (player.playbackState != Player.STATE_IDLE) player.stop()
                        if (player.mediaItemCount > 0) player.clearMediaItems()
                        val source = sessionSource
                        applyPlaybackVolume(source)
                        player.trackSelectionParameters = if (online != null) networkTracks else localTracks
                        player.setWakeMode(if (online != null || playplay != null) C.WAKE_MODE_NETWORK else C.WAKE_MODE_LOCAL)
                        if (source != null) {
                            val warm = adopted?.takeIf { it.source === source }
                            player.setMediaSource(warm?.media ?: mediaFor(source))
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
                    val source = sessionSource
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
                    mainHandler.removeCallbacks(verifyOutput)
                    sessionSource?.close()
                    diagnostics.discontinuity(currentPositionMs())
                    mainHandler.removeCallbacks(checkRoute)
                    renderers.detach()
                    mutatePlayer {
                        player.playWhenReady = false
                        player.stop()
                        player.clearMediaItems()
                    }
                    if (!replacing) {
                        ServiceCompat.stopForeground(this@LocalAudioService, ServiceCompat.STOP_FOREGROUND_REMOVE)
                        stopSelf()
                    }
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
        receiver = WatchConnectService(this, { DesktopConnectTransport(playPlayClient, receiver = true) },
            owner = { publisher.liveId?.takeIf { playplay != null && playplay?.mediaId == player.currentMediaItem?.mediaId } },
            position = { player.currentPosition.takeIf { it >= 0L } }, advancing = { player.isPlaying },
            safeOutput = ::hasAllowedMediaOutput,
            resume = { id ->
                publisher.liveId == id && coordinator.snapshot.phase == TrialPhase.PAUSED &&
                    coordinator.dispatch(TrialCommand.RESUME).phase.let {
                        it == TrialPhase.PLAYING || it == TrialPhase.PREPARING
                    }
            })
        ahead = ContinuationPreparer(player, mainHandler, watchPlayback.queue, preload,
            safe = { target ->
                publisher.liveId == target.owner && coordinator.snapshot.phase == TrialPhase.PLAYING &&
                    playplay?.mediaId == player.currentMediaItem?.mediaId && playplay != null &&
                    hasAllowedMediaOutput()
            },
            create = { target ->
                val song = target.item.song
                catalogSource(PlayPlayTrackRequest(song.id, song.name, song.artists.ifBlank { "Spotify" }))
            },
            mediaFor = ::mediaFor
        )

        player.addListener(
            object : Player.Listener {
                override fun onPositionDiscontinuity(oldPosition: Player.PositionInfo, newPosition: Player.PositionInfo, reason: Int) {
                    if (!internalMutation) {
                        diagnostics.discontinuity(oldPosition.positionMs, newPosition.positionMs)
                    }
                }

                override fun onTracksChanged(tracks: Tracks) {
                    val source = sessionSource ?: return
                    if (tracks.isEmpty || internalMutation || player.currentMediaItem?.mediaId != source.mediaId ||
                        tracks != player.currentTracks || !coordinator.snapshot.active
                    ) return
                    val clear = (source is OnlineMediaSource && source.input.license == null) ||
                        source is PlayPlayMediaSource
                    when {
                        clear && tracks.hasClearAudio() -> source.gate.onClearAudio()
                        !clear && tracks.hasWidevineAudio(allowUnselectedVideo = online != null) -> source.gate.onProtectedAudio()
                        else -> {
                            drmFailure = WidevineStep.FORMAT
                            val audio = tracks.groups.filter { it.type == C.TRACK_TYPE_AUDIO }
                            streamFailure = when {
                                audio.isEmpty() -> StreamIssue.AUDIO
                                audio.none { it.isSupported } && audio.none { group ->
                                    (0 until group.length).any { group.getTrackFormat(it).drmInitData != null }
                                } -> StreamIssue.DECODER
                                else -> StreamIssue.PROTECTED
                            }
                            coordinator.onPlayerError()
                            return
                        }
                    }
                    monitor?.track()
                    startWhenReady(source)
                }

                override fun onIsPlayingChanged(isPlaying: Boolean) {
                    receiver?.outputChanged(player.isPlaying)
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
                        Player.STATE_BUFFERING -> {
                            if (!internalMutation && player.playWhenReady && online != null) coordinator.onRebuffering()
                        }
                        Player.STATE_READY -> {
                            if (!internalMutation && player.isPlaying) {
                                coordinator.onPlaybackReady(isPlaying = true)
                            }
                        }
                        Player.STATE_ENDED -> {
                            if (internalMutation) return
                            if (watchSleepTimer.consumeEndOfTrack()) {
                                coordinator.onTrackEnded()
                                return
                            }
                            val id = publisher.liveId
                            if (id != null && watchPlayback.queue.ending(id)) return
                            val advance = id != null && coordinator.snapshot.phase == TrialPhase.PLAYING &&
                                player.playWhenReady && player.playerError == null &&
                                player.playbackSuppressionReason == Player.PLAYBACK_SUPPRESSION_REASON_NONE &&
                                hasAllowedMediaOutput() && watchPlayback.queue.naturalEnd(id)
                            // Keep this owner, its output callbacks and foreground lifetime until the
                            // replacement arrives. The normal prepare timeout bounds the handoff.
                            if (advance) {
                                if (watchPlayback.queue.automatic(id)) continuationProbe.ended()
                                coordinator.onRebuffering()
                            } else coordinator.onTrackEnded()
                        }
                        Player.STATE_IDLE -> {
                            if (!internalMutation && coordinator.snapshot.active) {
                                val error = player.playerError
                                if (error != null) {
                                    recordPlayerError(error)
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
                    recordPlayerError(error)
                    coordinator.onPlayerError()
                }
            }
        )

        val controlledPlayer = TrialForwardingPlayer(player, coordinator, {
            watchPlayback.queue.view.value?.takeIf { it.session == publisher.liveId && !it.busy }
        }) { document == null && sessionSource == null }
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
                                    .add(SessionCommand(ACTION_ONLINE_START, Bundle.EMPTY))
                                    .add(SessionCommand(ACTION_WIDEVINE_START, Bundle.EMPTY))
                                    .add(SessionCommand(ACTION_PLAYPLAY_START, Bundle.EMPTY))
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
                            if (args.containsKey(EXTRA_WATCH_OWNER) && args.getLong(EXTRA_WATCH_OWNER) != publisher.liveId) {
                                return Futures.immediateFuture(SessionResult(SessionError.ERROR_INVALID_STATE))
                            }
                            if (action != ACTION_TRIAL_STOP &&
                                (controller.packageName != packageName || controller.uid != applicationInfo.uid)
                            ) {
                                return Futures.immediateFuture(
                                    SessionResult(SessionError.ERROR_PERMISSION_DENIED)
                                )
                            }
                            if (action == ACTION_DOCUMENT_START || action == ACTION_TRIAL_START ||
                                action == ACTION_WIDEVINE_START || action == ACTION_ONLINE_START ||
                                action == ACTION_PLAYPLAY_START
                            ) {
                                val catalog = action == ACTION_PLAYPLAY_START
                                if (catalog && !watchStarts.consume(args.getLong(EXTRA_START_ATTEMPT))) {
                                    return Futures.immediateFuture(SessionResult(SessionError.ERROR_INVALID_STATE))
                                }
                                val previous = publisher.liveId?.takeIf { catalog && watchPlayback.queue.canReplace(it) }
                                if (previous == null && !coordinator.snapshot.allows(TrialCommand.START)) {
                                    return Futures.immediateFuture(SessionResult(SessionError.ERROR_INVALID_STATE))
                                }
                                val stream = if (action == ACTION_ONLINE_START) {
                                    OnlineInput.selected(args.getString(EXTRA_MANIFEST), args.getString(EXTRA_LICENSE_SERVER))
                                        ?: return Futures.immediateFuture(SessionResult(SessionError.ERROR_BAD_VALUE))
                                } else null
                                val file = if (action == ACTION_DOCUMENT_START || action == ACTION_WIDEVINE_START) {
                                    LocalDocument.selected(args.getString(EXTRA_DOCUMENT), args.getString(EXTRA_TITLE))
                                        ?: return Futures.immediateFuture(SessionResult(SessionError.ERROR_BAD_VALUE))
                                } else null
                                val input = if (action == ACTION_WIDEVINE_START) {
                                    WidevineInput.selected(file, args.getString(EXTRA_LICENSE_SERVER))
                                        ?: return Futures.immediateFuture(SessionResult(SessionError.ERROR_BAD_VALUE))
                                } else null
                                val playPlayRequest = if (action == ACTION_PLAYPLAY_START) {
                                    val store = AndroidPlayPlayDesktopStore(this@LocalAudioService)
                                    val trackId = args.getString(EXTRA_TRACK_ID)?.trim().orEmpty()
                                    val title = args.getString(EXTRA_TITLE)?.trim().orEmpty().ifBlank { "Spotify 曲目" }
                                    val artist = args.getString(EXTRA_ARTIST)?.trim().orEmpty().ifBlank { "Spotify" }
                                    if (!store.isEnabled() || !PlayPlayNative.isAvailable ||
                                        runCatching { store.loadCredentials() }.getOrNull() == null ||
                                        !trackId.matches(Regex("[A-Za-z0-9]{22}"))
                                    ) {
                                        return Futures.immediateFuture(SessionResult(SessionError.ERROR_BAD_VALUE))
                                    }
                                    PlayPlayTrackRequest(trackId, title, artist)
                                } else null
                                val automatic = previous != null && watchPlayback.queue.automatic(previous)
                                var pick: AheadPick<PreparedItem>? = null
                                if (previous != null) {
                                    // Validate the whole request first. No suspension or owner gap between
                                    // releasing the old item and starting the new one on the main looper.
                                    if (!hasAllowedMediaOutput()) {
                                        coordinator.onOutputDisconnected()
                                        return Futures.immediateFuture(SessionResult(SessionError.ERROR_INVALID_STATE))
                                    }
                                    // The command, owner, authorization and output are already validated.
                                    // Take before the old publisher retires and invalidates its queue.
                                    val target = if (automatic && playPlayRequest != null) {
                                        watchPlayback.queue.handoff(previous, playPlayRequest.trackId)
                                    } else null
                                    pick = ahead?.take(target)
                                    replacing = true
                                    try {
                                        if (watchPlayback.queue.ending(previous)) coordinator.onTrackEnded()
                                        else coordinator.dispatch(TrialCommand.STOP)
                                    } finally { replacing = false }
                                }
                                document = file
                                adopted = pick?.item
                                sessionSource = when {
                                    stream != null -> OnlineMediaSource(stream, "online-${++sourceSerial}")
                                    input != null -> WidevineMediaSource(input, "widevine-${++sourceSerial}")
                                    playPlayRequest != null -> adopted?.source ?: catalogSource(playPlayRequest)
                                    else -> null
                                }
                                startAttempt = args.getLong(EXTRA_START_ATTEMPT)
                                loadControl.startingItem = if (automatic) sessionSource?.mediaId else null
                                if (automatic) continuationProbe.starting(startAttempt, pick?.status ?: AheadStatus.COLD)
                                else continuationProbe.cancel()
                                playerErrorCode = null
                                streamFailure = null
                                monitor = stream?.let { StreamMonitor(it) { report -> lastStream.value = report } }
                                drmFailure = null
                                if (input != null) lastWidevineStep.value = WidevineStep.READING
                                publisher.close()
                                publisher = newPublisher(when {
                                    stream != null -> WatchSource.ONLINE
                                    input != null -> WatchSource.WIDEVINE
                                    playPlayRequest != null -> WatchSource.PLAYPLAY
                                    file != null -> WatchSource.DOCUMENT
                                    else -> WatchSource.SAMPLE
                                })
                            }
                            val updated =
                                when (action) {
                                    ACTION_ONLINE_START, ACTION_WIDEVINE_START, ACTION_DOCUMENT_START,
                                    ACTION_PLAYPLAY_START, ACTION_TRIAL_START -> coordinator.dispatch(TrialCommand.START)
                                    ACTION_TRIAL_PAUSE -> coordinator.dispatch(TrialCommand.PAUSE)
                                    ACTION_TRIAL_RESUME -> coordinator.dispatch(TrialCommand.RESUME)
                                    ACTION_TRIAL_OTHER -> if (document == null && sessionSource == null) {
                                        coordinator.dispatch(TrialCommand.OTHER)
                                    } else coordinator.snapshot
                                    ACTION_TRIAL_STOP -> coordinator.dispatch(TrialCommand.STOP)
                                    ACTION_TRIAL_SYNC -> coordinator.syncPosition()
                                    else -> return Futures.immediateFuture(
                                        SessionResult(SessionError.ERROR_NOT_SUPPORTED)
                                    )
                                }
                            return Futures.immediateFuture(
                                SessionResult(SessionResult.RESULT_SUCCESS, updated.sessionExtras())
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
        PlayPlayPreferences.removeVolumeListener(normalizationListener)
        receiver?.close()
        receiver = null
        ahead?.close()
        ahead = null
        adopted = null
        releaseIdleStartConnection()
        continuationProbe.cancel()
        loadControl.startingItem = null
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
        mainHandler.removeCallbacks(verifyOutput)
        mainHandler.removeCallbacks(checkRoute)
        renderers.detach()

        mediaSession?.release()
        mediaSession = null

        exoPlayer?.release()
        exoPlayer = null

        super.onDestroy()
    }

    private fun TrialSnapshot.sessionExtras() = toBundle().apply {
        if (startAttempt != 0L) {
            putLong(EXTRA_START_ATTEMPT, startAttempt)
            if (phase == TrialPhase.FAILED) playerErrorCode?.let { putInt(EXTRA_PLAYER_ERROR, it) }
        }
    }

    private fun recordPlayerError(error: PlaybackException) {
        playerErrorCode = error.errorCode
        if (online != null) streamFailure = streamIssue(error.errorCode, error)
        else if (sessionSource != null) drmFailure = widevineFailure(error.errorCode)
    }

    private fun catalogSource(request: PlayPlayTrackRequest) =
        PlayPlayMediaSource(request, playPlayClient, "playplay-${++sourceSerial}") { source ->
            applyPlaybackVolume(source)
        }

    private fun applyPlaybackVolume(source: SessionMediaSource? = sessionSource) {
        val player = exoPlayer ?: return
        if (source !== sessionSource) return
        val factor = if (source is PlayPlayMediaSource && PlayPlayPreferences.isNormalizationEnabled()) {
            source.normalizationFactor()
        } else {
            1.0f
        }
        if (player.volume != factor) {
            player.volume = factor
        }
    }

    private fun mediaFor(source: SessionMediaSource): MediaSource = source.create(this, mainHandler) {
        if (sessionSource === source && exoPlayer?.currentMediaItem?.mediaId == source.mediaId) {
            monitor?.licensed()
            source.gate.onLicense()
            startWhenReady(source)
        }
    }

    private fun startWhenReady(source: SessionMediaSource) {
        val player = exoPlayer ?: return
        val owner = engine ?: return
        if (sessionSource !== source || player.currentMediaItem?.mediaId != source.mediaId ||
            owner.snapshot.phase != TrialPhase.PREPARING
        ) return
        if (!hasAllowedMediaOutput()) {
            owner.onOutputDisconnected()
            return
        }
        if (source is WidevineMediaSource) lastWidevineStep.value = source.gate.pendingStep
        if (source.gate.takeStart(owner.snapshot.phase, safeOutput = true)) {
            try {
                applyPlaybackVolume(source)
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
        if (snapshot.phase == TrialPhase.PLAYING || !snapshot.active) {
            // Only detach after the period is in use, or after an abandoned start.
            adopted?.let { ahead?.detach(it) }
            adopted = null
        }
        if (snapshot.phase != TrialPhase.PREPARING) loadControl.startingItem = null
        if (snapshot.phase == TrialPhase.PLAYING) continuationProbe.playing(startAttempt)
        if (!snapshot.active || snapshot.phase == TrialPhase.PAUSED) {
            releaseIdleStartConnection()
            // Retiring the ended owner is part of a single synchronous handoff.
            if (!replacing) continuationProbe.cancel()
        }
        if (snapshot.phase == TrialPhase.PREPARING) {
            // The engine publishes PREPARING before replacing the previous item.
            diagnostics.discontinuity(exoPlayer?.currentPosition ?: 0L)
            renderers.detach()
        }
        mainHandler.removeCallbacks(verifyOutput)
        monitor?.let { current ->
            current.update(snapshot.phase, streamFailure)
            if (current.report.stage == StreamStage.VERIFYING) mainHandler.postDelayed(verifyOutput, 500)
        }
        (sessionSource as? WidevineMediaSource)?.let { source ->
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
                title = playplay?.request?.title ?: online?.input?.title ?: document?.title ?: snapshot.title,
                artist = playplay?.request?.artist ?: online?.input?.label ?: when {
                    sessionSource != null -> WatchSource.WIDEVINE.label
                    document != null -> WatchSource.DOCUMENT.label
                    else -> "内置离线样音"
                },
                positionMs = snapshot.positionMs,
                durationMs = snapshot.durationMs,
                catalogTrackId = playplay?.request?.trackId
            )
        )
        val wearSyncKey = if (!snapshot.active) "IDLE" else "${snapshot.phase.name}:${playplay?.request?.title ?: snapshot.title}"
        if (wearSyncKey != lastWearSyncKey) {
            lastWearSyncKey = wearSyncKey
            SpotfurryWearSync.requestUpdates(this)
        }
        mediaSession?.setSessionExtras(snapshot.sessionExtras())
        if (!snapshot.active) {
            sessionSource = null
            monitor = null
            document = null
            exoPlayer?.let { if (it.volume != 1.0f) it.volume = 1.0f }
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
        private val queue: () -> com.weifurry.spotfurry.playback.WatchQueueView?,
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
            if (hasNextMediaItem()) {
                builder.add(Player.COMMAND_SEEK_TO_NEXT).add(Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM)
            } else {
                builder.remove(Player.COMMAND_SEEK_TO_NEXT).remove(Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM)
            }
            if (hasPreviousMediaItem()) {
                builder.add(Player.COMMAND_SEEK_TO_PREVIOUS).add(Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM)
            } else {
                builder.remove(Player.COMMAND_SEEK_TO_PREVIOUS).remove(Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM)
            }
            return builder.build()
        }

        override fun isCommandAvailable(command: Int): Boolean =
            availableCommands.contains(command)

        override fun hasNextMediaItem(): Boolean = queue()?.canNext == true ||
            (isSample() && engine.snapshot.allows(TrialCommand.OTHER))

        override fun hasPreviousMediaItem(): Boolean = queue()?.canPrevious == true ||
            (isSample() && engine.snapshot.allows(TrialCommand.OTHER))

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
            else queue()?.takeIf { it.canNext }?.let { watchPlayback.queue.next(it.session) }
        }

        override fun seekToNextMediaItem() = seekToNext()

        override fun seekToPrevious() {
            if (isSample()) engine.dispatch(TrialCommand.OTHER)
            else queue()?.takeIf { it.canPrevious }?.let { watchPlayback.queue.previous(it.session) }
        }

        override fun seekToPreviousMediaItem() = seekToPrevious()
    }

    internal companion object {
        private val lastStream = MutableStateFlow<StreamReport?>(null)
        val streamReport = lastStream.asStateFlow()
        const val ACTION_ONLINE_START = "com.weifurry.spotfurry.audio.ONLINE_START"
        const val EXTRA_MANIFEST = "stream_manifest"
        private val lastReport = MutableStateFlow<TrialReport?>(null)
        val trialReport = lastReport.asStateFlow()
        private const val SESSION_ID = "spotfurry_local_audio_trial"
        private val SAMPLE_RAW_RESOURCES = listOf(R.raw.local_morning, R.raw.local_night)

        private val lastWidevineStep = MutableStateFlow<WidevineStep?>(null)
        val widevineStep = lastWidevineStep.asStateFlow()
        const val ACTION_WIDEVINE_START = "com.weifurry.spotfurry.audio.WIDEVINE_START"
        const val EXTRA_LICENSE_SERVER = "license_server"
        const val EXTRA_WATCH_OWNER = "com.weifurry.spotfurry.audio.WATCH_OWNER"
        const val ACTION_PLAYPLAY_START = "com.weifurry.spotfurry.audio.PLAYPLAY_START"
        const val EXTRA_TRACK_ID = "playplay_track_id"
        const val EXTRA_ARTIST = "playplay_artist"
        const val ACTION_DOCUMENT_START = "com.weifurry.spotfurry.audio.DOCUMENT_START"
        const val EXTRA_DOCUMENT = "document"
        const val EXTRA_TITLE = "title"
        const val ACTION_TRIAL_START = "com.weifurry.spotfurry.audio.TRIAL_START"
        const val ACTION_TRIAL_PAUSE = "com.weifurry.spotfurry.audio.TRIAL_PAUSE"
        const val ACTION_TRIAL_RESUME = "com.weifurry.spotfurry.audio.TRIAL_RESUME"
        const val ACTION_TRIAL_OTHER = "com.weifurry.spotfurry.audio.TRIAL_OTHER"
        const val ACTION_TRIAL_STOP = "com.weifurry.spotfurry.audio.TRIAL_STOP"
        const val ACTION_TRIAL_SYNC = "com.weifurry.spotfurry.audio.TRIAL_SYNC"

        const val EXTRA_START_ATTEMPT = "start_attempt"
        const val EXTRA_PLAYER_ERROR = "player_error_code"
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

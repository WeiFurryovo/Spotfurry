package com.weifurry.spotfurry.spotifynative

import com.weifurry.spotfurry.playback.WatchPhase
import com.weifurry.spotfurry.playback.WatchSource
import com.weifurry.spotfurry.playback.WatchTrack
import com.weifurry.spotfurry.playback.watchPlayback
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import androidx.annotation.OptIn
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.common.SimpleBasePlayer
import androidx.media3.common.util.UnstableApi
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
import java.io.File
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/**
 * Foreground MediaSessionService owning the native librespot session, Android AudioTrack,
 * partial WakeLock, audio focus, headphone-only safety and Wear OS system media controls.
 */
@OptIn(UnstableApi::class)
class SpotifyNativeAudioService : MediaSessionService() {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val nativeExecutor: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "spotfurry-native-cmd").apply { isDaemon = true }
    }
    private val json = Json { ignoreUnknownKeys = true }

    private lateinit var audioManager: AudioManager
    private lateinit var powerManager: PowerManager
    private lateinit var credentialStore: LibrespotCredentialStore

    private var wakeLock: PowerManager.WakeLock? = null
    private var focusRequest: AudioFocusRequest? = null
    private var hasAudioFocus = false
    private var noisyReceiverRegistered = false
    private var deviceCallbackRegistered = false

    private val trackLifecycleLock = Any()
    @Volatile
    private var activeTrack: AudioTrack? = null
    private val sinkPaused = AtomicBoolean(false)
    private val sinkStopped = AtomicBoolean(true)

    private var stateMachine: SpotifyNativeStateMachine? = null
    private val publisher = watchPlayback.Publisher(
        WatchSource.NATIVE,
        stop = { stateMachine?.stop() },
        pause = { stateMachine?.pause() }
    )

    private var sessionPlayer: NativeSessionPlayer? = null
    private var mediaSession: MediaSession? = null

    private val audioFocusListener =
        AudioManager.OnAudioFocusChangeListener { focusChange ->
            when (focusChange) {
                AudioManager.AUDIOFOCUS_LOSS,
                AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> {
                    hasAudioFocus = false
                    sinkPaused.set(true)
                    pauseAndFlushTrackImmediate()
                    mainHandler.post { stateMachine?.onAudioFocusLost() }
                }
                AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                    activeTrack?.setVolume(0.25f)
                }
                AudioManager.AUDIOFOCUS_GAIN -> {
                    hasAudioFocus = true
                    activeTrack?.setVolume(1.0f)
                }
            }
        }

    private val noisyReceiver =
        object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                if (intent?.action == AudioManager.ACTION_AUDIO_BECOMING_NOISY) {
                    sinkStopped.set(true)
                    pauseAndFlushTrackImmediate()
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
                    sinkStopped.set(true)
                    pauseAndFlushTrackImmediate()
                    stateMachine?.onOutputDisconnected()
                }
            }
        }

    private val nativeCallbacks =
        object : LibrespotCallbacks {
            override fun onSinkStart(sampleRate: Int, channels: Int): Boolean {
                if (sinkStopped.get() || !hasSafeHeadphoneOutput()) {
                    mainHandler.post { stateMachine?.onOutputDisconnected() }
                    return false
                }
                if (!requestMediaAudioFocus()) {
                    mainHandler.post { stateMachine?.onAudioFocusLost() }
                    return false
                }
                return synchronized(trackLifecycleLock) {
                    releaseAudioTrackLocked()
                    val channelMask =
                        if (channels == 1) AudioFormat.CHANNEL_OUT_MONO else AudioFormat.CHANNEL_OUT_STEREO
                    val minBuffer =
                        AudioTrack.getMinBufferSize(
                            sampleRate,
                            channelMask,
                            AudioFormat.ENCODING_PCM_16BIT
                        )
                    if (minBuffer <= 0) return@synchronized false
                    val bufferSize = maxOf(minBuffer * 3, MIN_AUDIO_BUFFER_BYTES)
                    val attributes =
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                            .build()
                    val format =
                        AudioFormat.Builder()
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setSampleRate(sampleRate)
                            .setChannelMask(channelMask)
                            .build()
                    try {
                        val track =
                            AudioTrack.Builder()
                                .setAudioAttributes(attributes)
                                .setAudioFormat(format)
                                .setBufferSizeInBytes(bufferSize)
                                .setTransferMode(AudioTrack.MODE_STREAM)
                                .build()
                        if (track.state != AudioTrack.STATE_INITIALIZED) {
                            track.release()
                            return@synchronized false
                        }
                        sinkPaused.set(false)
                        sinkStopped.set(false)
                        track.play()
                        activeTrack = track
                        true
                    } catch (_: Exception) {
                        false
                    }
                }
            }

            override fun onSinkWrite(samples: ShortArray, length: Int): Int {
                if (sinkStopped.get() || !hasSafeHeadphoneOutput()) {
                    return -1
                }
                if (sinkPaused.get()) {
                    // Drop any brief in-flight packet while librespot handles pause() without
                    // returning a fatal SinkError that would tear down the track.
                    return 0
                }
                val track = activeTrack ?: return -1
                if (length <= 0) return 0
                return try {
                    val result = track.write(samples, 0, length, AudioTrack.WRITE_BLOCKING)
                    when {
                        sinkStopped.get() -> -1
                        sinkPaused.get() -> 0
                        result < 0 -> -1
                        else -> result
                    }
                } catch (_: IllegalStateException) {
                    if (sinkPaused.get() && !sinkStopped.get()) 0 else -1
                }
            }

            override fun onSinkStop() {
                synchronized(trackLifecycleLock) {
                    releaseAudioTrackLocked()
                }
            }

            override fun onPlayerEvent(
                kind: String,
                trackUri: String,
                title: String,
                artist: String,
                positionMs: Long,
                durationMs: Long,
                detail: String
            ) {
                mainHandler.post {
                    stateMachine?.onNativeEvent(
                        kind = kind,
                        trackUri = trackUri,
                        title = title,
                        artist = artist,
                        positionMs = positionMs,
                        durationMs = durationMs,
                        detail = detail
                    )
                }
            }
        }

    override fun onCreate() {
        super.onCreate()
        audioManager = getSystemService(AudioManager::class.java)
        powerManager = getSystemService(PowerManager::class.java)
        credentialStore = LibrespotCredentialStore(this)

        if (LibrespotBridge.isAvailable) {
            val tempDirPath = File(cacheDir, "librespot_tmp").apply { mkdirs() }.absolutePath
            LibrespotBridge.nativeInit(nativeCallbacks, tempDirPath)
        }

        val backend =
            object : NativePlaybackBackend {
                override fun hasSafeOutput(): Boolean = hasSafeHeadphoneOutput()

                override fun hasStoredCredentials(): Boolean = credentialStore.hasCredentials()

                override fun isNativeLibraryAvailable(): Boolean = LibrespotBridge.isAvailable

                override fun startTrack(item: NativeTrackItem, generation: Int) {
                    sinkPaused.set(false)
                    sinkStopped.set(false)
                    nativeExecutor.execute {
                        try {
                            ensureNativeSessionConnected()
                            mainHandler.post { stateMachine?.onBackendTrackLoaded(generation) }
                            LibrespotBridge.nativeLoadTrack(item.uri, true, 0)
                        } catch (e: Exception) {
                            val message = sanitizeNativeError(e.message)
                            mainHandler.post {
                                stateMachine?.onBackendConnectFailed(generation, message)
                            }
                        }
                    }
                }

                override fun pauseNative() {
                    sinkPaused.set(true)
                    pauseAndFlushTrackImmediate()
                    abandonMediaAudioFocus()
                    if (LibrespotBridge.isAvailable) {
                        nativeExecutor.execute {
                            runCatching { LibrespotBridge.nativePause() }
                        }
                    }
                }

                override fun resumeNative(): Boolean {
                    if (!hasSafeHeadphoneOutput()) return false
                    if (!requestMediaAudioFocus()) return false
                    sinkPaused.set(false)
                    sinkStopped.set(false)
                    activeTrack?.let { track ->
                        runCatching {
                            if (track.state == AudioTrack.STATE_INITIALIZED) {
                                track.play()
                            }
                        }
                    }
                    if (LibrespotBridge.isAvailable) {
                        nativeExecutor.execute {
                            runCatching { LibrespotBridge.nativePlay() }
                        }
                    }
                    return true
                }

                override fun stopAndRelease(disconnectSession: Boolean) {
                    sinkPaused.set(false)
                    sinkStopped.set(true)
                    pauseAndFlushTrackImmediate()
                    abandonMediaAudioFocus()
                    releaseWakeLock()
                    if (LibrespotBridge.isAvailable) {
                        nativeExecutor.execute {
                            runCatching { LibrespotBridge.nativeStop() }
                            if (disconnectSession) {
                                runCatching { LibrespotBridge.nativeDisconnect() }
                            }
                            synchronized(trackLifecycleLock) {
                                releaseAudioTrackLocked()
                            }
                        }
                    } else {
                        synchronized(trackLifecycleLock) {
                            releaseAudioTrackLocked()
                        }
                    }
                    ServiceCompat.stopForeground(
                        this@SpotifyNativeAudioService,
                        ServiceCompat.STOP_FOREGROUND_REMOVE
                    )
                    stopSelf()
                }
            }

        val machine =
            SpotifyNativeStateMachine(
                backend = backend,
                onSnapshotChanged = ::onSnapshotUpdated
            )
        stateMachine = machine

        val player = NativeSessionPlayer(machine)
        sessionPlayer = player

        val stopButton =
            CommandButton.Builder(CommandButton.ICON_STOP)
                .setDisplayName("停止")
                .setSessionCommand(SessionCommand(ACTION_NATIVE_STOP, Bundle.EMPTY))
                .build()

        val launchIntent =
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
        val sessionActivity =
            PendingIntent.getActivity(
                this,
                1,
                launchIntent,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )

        val session =
            MediaSession.Builder(this, player)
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
                                    .add(SessionCommand(ACTION_NATIVE_STOP, Bundle.EMPTY))
                            if (controller.packageName == packageName) {
                                builder
                                    .add(SessionCommand(ACTION_NATIVE_PAIR_TOKEN, Bundle.EMPTY))
                                    .add(SessionCommand(ACTION_NATIVE_PLAY_QUEUE, Bundle.EMPTY))
                                    .add(SessionCommand(ACTION_NATIVE_REPLAY, Bundle.EMPTY))
                                    .add(SessionCommand(ACTION_NATIVE_PAUSE, Bundle.EMPTY))
                                    .add(SessionCommand(ACTION_NATIVE_RESUME, Bundle.EMPTY))
                                    .add(SessionCommand(ACTION_NATIVE_NEXT, Bundle.EMPTY))
                                    .add(SessionCommand(ACTION_NATIVE_PREVIOUS, Bundle.EMPTY))
                                    .add(SessionCommand(ACTION_NATIVE_CLEAR_AUTH, Bundle.EMPTY))
                                    .add(SessionCommand(ACTION_NATIVE_SYNC, Bundle.EMPTY))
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
                            if (action != ACTION_NATIVE_STOP && controller.packageName != packageName) {
                                return Futures.immediateFuture(
                                    SessionResult(SessionError.ERROR_PERMISSION_DENIED)
                                )
                            }
                            return when (action) {
                                ACTION_NATIVE_PAIR_TOKEN -> pairWithAccessToken(args, machine)
                                ACTION_NATIVE_PLAY_QUEUE -> {
                                    val queueJson = args.getString(EXTRA_QUEUE_JSON).orEmpty()
                                    val startIndex = args.getInt(EXTRA_START_INDEX, 0)
                                    val items =
                                        runCatching {
                                            json.decodeFromString<List<NativeTrackItem>>(queueJson)
                                        }.getOrDefault(emptyList())
                                    val updated = machine.playQueue(items, startIndex)
                                    Futures.immediateFuture(
                                        SessionResult(SessionResult.RESULT_SUCCESS, updated.toBundle())
                                    )
                                }
                                ACTION_NATIVE_REPLAY ->
                                    Futures.immediateFuture(
                                        SessionResult(
                                            SessionResult.RESULT_SUCCESS,
                                            machine.replayCurrent().toBundle()
                                        )
                                    )
                                ACTION_NATIVE_PAUSE ->
                                    Futures.immediateFuture(
                                        SessionResult(
                                            SessionResult.RESULT_SUCCESS,
                                            machine.pause().toBundle()
                                        )
                                    )
                                ACTION_NATIVE_RESUME ->
                                    Futures.immediateFuture(
                                        SessionResult(
                                            SessionResult.RESULT_SUCCESS,
                                            machine.resume().toBundle()
                                        )
                                    )
                                ACTION_NATIVE_NEXT ->
                                    Futures.immediateFuture(
                                        SessionResult(
                                            SessionResult.RESULT_SUCCESS,
                                            machine.skipNext().toBundle()
                                        )
                                    )
                                ACTION_NATIVE_PREVIOUS ->
                                    Futures.immediateFuture(
                                        SessionResult(
                                            SessionResult.RESULT_SUCCESS,
                                            machine.skipPrevious().toBundle()
                                        )
                                    )
                                ACTION_NATIVE_STOP ->
                                    Futures.immediateFuture(
                                        SessionResult(
                                            SessionResult.RESULT_SUCCESS,
                                            machine.stop().toBundle()
                                        )
                                    )
                                ACTION_NATIVE_CLEAR_AUTH -> {
                                    runCatching { credentialStore.clear() }
                                    Futures.immediateFuture(
                                        SessionResult(
                                            SessionResult.RESULT_SUCCESS,
                                            machine.clearCredentials().toBundle()
                                        )
                                    )
                                }
                                ACTION_NATIVE_SYNC ->
                                    Futures.immediateFuture(
                                        SessionResult(
                                            SessionResult.RESULT_SUCCESS,
                                            machine.refreshPairingState().toBundle()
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
        mediaSession = session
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
        if (current == null || current.phase != NativePlaybackPhase.PLAYING) {
            stateMachine?.stop()
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    override fun onDestroy() {
        publisher.close()
        sinkPaused.set(false)
        sinkStopped.set(true)
        pauseAndFlushTrackImmediate()
        abandonMediaAudioFocus()
        releaseWakeLock()

        if (deviceCallbackRegistered) {
            audioManager.unregisterAudioDeviceCallback(audioDeviceCallback)
            deviceCallbackRegistered = false
        }
        if (noisyReceiverRegistered) {
            unregisterReceiver(noisyReceiver)
            noisyReceiverRegistered = false
        }

        if (LibrespotBridge.isAvailable) {
            nativeExecutor.execute {
                runCatching { LibrespotBridge.nativeDisconnect() }
                synchronized(trackLifecycleLock) { releaseAudioTrackLocked() }
            }
        } else {
            synchronized(trackLifecycleLock) { releaseAudioTrackLocked() }
        }
        nativeExecutor.shutdown()

        mediaSession?.release()
        mediaSession = null
        sessionPlayer = null
        stateMachine = null

        super.onDestroy()
    }

    private fun pairWithAccessToken(
        args: Bundle,
        machine: SpotifyNativeStateMachine
    ): ListenableFuture<SessionResult> {
        val future = SettableFuture.create<SessionResult>()
        val accessToken = args.getString(EXTRA_ACCESS_TOKEN).orEmpty().trim()
        if (accessToken.isEmpty()) {
            val failed = machine.onPairingFailed("缺少 Spotify 访问令牌")
            future.set(SessionResult(SessionResult.RESULT_SUCCESS, failed.toBundle()))
            return future
        }
        if (!LibrespotBridge.isAvailable) {
            val failed = machine.onPairingFailed(LibrespotBridge.unavailableReason ?: "本机音频内核不可用")
            future.set(SessionResult(SessionResult.RESULT_SUCCESS, failed.toBundle()))
            return future
        }

        val deviceId = credentialStore.getOrCreateDeviceId()
        nativeExecutor.execute {
            try {
                val reusableJson = LibrespotBridge.nativeConnectWithAccessToken(accessToken, deviceId)
                if (reusableJson.isBlank()) {
                    throw IllegalStateException("Spotify 未返回可复用凭证，请重试")
                }
                credentialStore.save(LibrespotStoredAuth(reusableJson, deviceId))
                mainHandler.post {
                    val updated = machine.onPairingSucceeded()
                    future.set(SessionResult(SessionResult.RESULT_SUCCESS, updated.toBundle()))
                }
            } catch (e: Exception) {
                val message = sanitizeNativeError(e.message)
                mainHandler.post {
                    val updated = machine.onPairingFailed(message)
                    future.set(SessionResult(SessionResult.RESULT_SUCCESS, updated.toBundle()))
                }
            }
        }
        return future
    }

    private fun ensureNativeSessionConnected() {
        if (!LibrespotBridge.isAvailable) {
            throw IllegalStateException(LibrespotBridge.unavailableReason ?: "本机音频内核不可用")
        }
        if (LibrespotBridge.nativeIsConnected()) return

        val stored = credentialStore.load()
            ?: throw IllegalStateException("尚未完成手表本机 Spotify 配对")
        val updatedJson =
            LibrespotBridge.nativeConnectWithCredentials(stored.credentialsJson, stored.deviceId)
        if (updatedJson.isNotBlank() && updatedJson != stored.credentialsJson) {
            runCatching {
                credentialStore.save(stored.copy(credentialsJson = updatedJson))
            }
        }
    }

    private fun onSnapshotUpdated(snapshot: NativePlaybackSnapshot) {
        if (snapshot.holdsWakeLock) {
            acquireWakeLock()
        } else {
            releaseWakeLock()
        }
        publisher.update(
            if (!snapshot.active) null else WatchTrack(
                phase = when (snapshot.phase) {
                    NativePlaybackPhase.PLAYING -> WatchPhase.PLAYING
                    NativePlaybackPhase.PAUSED -> WatchPhase.PAUSED
                    else -> WatchPhase.WAITING
                },
                title = snapshot.title,
                artist = snapshot.artist,
                positionMs = snapshot.positionMs,
                durationMs = snapshot.durationMs
            )
        )
        mediaSession?.setSessionExtras(snapshot.toBundle())
        sessionPlayer?.notifyStateChanged()
    }

    private fun hasSafeHeadphoneOutput(): Boolean =
        AudioOutputPolicy.hasAllowedOutput(this, audioManager)

    private fun requestMediaAudioFocus(): Boolean {
        if (hasAudioFocus) return true
        val attributes =
            AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                .build()
        val request =
            AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                .setAudioAttributes(attributes)
                .setAcceptsDelayedFocusGain(false)
                .setOnAudioFocusChangeListener(audioFocusListener, mainHandler)
                .build()
        focusRequest = request
        val granted = audioManager.requestAudioFocus(request) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        hasAudioFocus = granted
        return granted
    }

    private fun abandonMediaAudioFocus() {
        focusRequest?.let { req ->
            runCatching { audioManager.abandonAudioFocusRequest(req) }
        }
        focusRequest = null
        hasAudioFocus = false
    }

    private fun pauseAndFlushTrackImmediate() {
        activeTrack?.let { track ->
            runCatching {
                if (track.state == AudioTrack.STATE_INITIALIZED) {
                    track.pause()
                    track.flush()
                }
            }
        }
    }

    private fun releaseAudioTrackLocked() {
        val existing = activeTrack
        activeTrack = null
        if (existing != null) {
            runCatching {
                if (existing.state == AudioTrack.STATE_INITIALIZED) {
                    existing.pause()
                    existing.flush()
                    existing.stop()
                }
            }
            runCatching { existing.release() }
        }
    }

    private fun acquireWakeLock() {
        val lock =
            wakeLock
                ?: powerManager
                    .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, WAKE_LOCK_TAG)
                    .apply { setReferenceCounted(false) }
                    .also { wakeLock = it }
        if (!lock.isHeld) {
            lock.acquire(WAKE_LOCK_TIMEOUT_MS)
        }
    }

    private fun releaseWakeLock() {
        wakeLock?.let { lock ->
            if (lock.isHeld) {
                runCatching { lock.release() }
            }
        }
    }

    private fun sanitizeNativeError(raw: String?): String = formatNativeLibrespotError(raw)

    private class NativeSessionPlayer(
        private val machine: SpotifyNativeStateMachine
    ) : SimpleBasePlayer(Looper.getMainLooper()) {

        fun notifyStateChanged() {
            invalidateState()
        }

        override fun getState(): State {
            val snap = machine.snapshot
            val playbackState =
                when (snap.phase) {
                    NativePlaybackPhase.CONNECTING,
                    NativePlaybackPhase.LOADING -> Player.STATE_BUFFERING
                    NativePlaybackPhase.PLAYING,
                    NativePlaybackPhase.PAUSED -> Player.STATE_READY
                    NativePlaybackPhase.ENDED -> Player.STATE_ENDED
                    else -> Player.STATE_IDLE
                }
            val playWhenReady =
                snap.phase == NativePlaybackPhase.CONNECTING ||
                    snap.phase == NativePlaybackPhase.LOADING ||
                    snap.phase == NativePlaybackPhase.PLAYING

            val commands =
                Player.Commands.Builder()
                    .add(Player.COMMAND_PLAY_PAUSE)
                    .add(Player.COMMAND_STOP)
                    .add(Player.COMMAND_GET_CURRENT_MEDIA_ITEM)
                    .add(Player.COMMAND_GET_METADATA)
                    .add(Player.COMMAND_GET_TIMELINE)
                    .apply {
                        if (snap.hasNext) {
                            add(Player.COMMAND_SEEK_TO_NEXT)
                            add(Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM)
                        }
                        if (snap.hasPrevious) {
                            add(Player.COMMAND_SEEK_TO_PREVIOUS)
                            add(Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM)
                        }
                    }
                    .build()

            val builder =
                State.Builder()
                    .setAvailableCommands(commands)
                    .setPlaybackState(playbackState)
                    .setPlayWhenReady(playWhenReady, Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST)
                    .setContentPositionMs { snap.positionMs }

            if (snap.active && snap.hasTrack) {
                val metadata =
                    MediaMetadata.Builder()
                        .setTitle(snap.title)
                        .setArtist(snap.artist.ifBlank { "Spotify 本机播放" })
                        .setSubtitle("Spotfurry 手表独立播放")
                        .setIsPlayable(true)
                        .build()
                val itemData =
                    MediaItemData.Builder(snap.trackUri)
                        .setMediaItem(
                            MediaItem.Builder()
                                .setMediaId(snap.trackUri)
                                .setMediaMetadata(metadata)
                                .build()
                        )
                        .setMediaMetadata(metadata)
                        .setDurationUs(
                            if (snap.durationMs > 0L) snap.durationMs * 1_000L
                            else androidx.media3.common.C.TIME_UNSET
                        )
                        .build()
                builder
                    .setPlaylist(listOf(itemData))
                    .setCurrentMediaItemIndex(0)
            } else {
                builder.setPlaylist(emptyList())
            }

            return builder.build()
        }

        override fun handleSetPlayWhenReady(playWhenReady: Boolean): ListenableFuture<*> {
            if (playWhenReady) {
                // Only resume an explicitly paused session from system controls;
                // never auto-start inactive playback from stray media buttons.
                if (machine.snapshot.phase == NativePlaybackPhase.PAUSED) {
                    machine.resume()
                }
            } else {
                machine.pause()
            }
            return Futures.immediateVoidFuture()
        }

        override fun handleStop(): ListenableFuture<*> {
            machine.stop()
            return Futures.immediateVoidFuture()
        }

        override fun handleSeek(
            mediaItemIndex: Int,
            positionMs: Long,
            seekCommand: Int
        ): ListenableFuture<*> {
            when (seekCommand) {
                Player.COMMAND_SEEK_TO_NEXT,
                Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM -> machine.skipNext()
                Player.COMMAND_SEEK_TO_PREVIOUS,
                Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM -> machine.skipPrevious()
            }
            return Futures.immediateVoidFuture()
        }
    }

    internal companion object {
        private const val SESSION_ID = "spotfurry_spotify_native_player"
        private const val WAKE_LOCK_TAG = "Spotfurry:NativeSpotifyPlayback"
        private const val WAKE_LOCK_TIMEOUT_MS = 15 * 60_000L
        private const val MIN_AUDIO_BUFFER_BYTES = 16_384

        const val ACTION_NATIVE_PAIR_TOKEN = "com.weifurry.spotfurry.spotifynative.PAIR_TOKEN"
        const val ACTION_NATIVE_PLAY_QUEUE = "com.weifurry.spotfurry.spotifynative.PLAY_QUEUE"
        const val ACTION_NATIVE_REPLAY = "com.weifurry.spotfurry.spotifynative.REPLAY"
        const val ACTION_NATIVE_PAUSE = "com.weifurry.spotfurry.spotifynative.PAUSE"
        const val ACTION_NATIVE_RESUME = "com.weifurry.spotfurry.spotifynative.RESUME"
        const val ACTION_NATIVE_NEXT = "com.weifurry.spotfurry.spotifynative.NEXT"
        const val ACTION_NATIVE_PREVIOUS = "com.weifurry.spotfurry.spotifynative.PREVIOUS"
        const val ACTION_NATIVE_STOP = "com.weifurry.spotfurry.spotifynative.STOP"
        const val ACTION_NATIVE_CLEAR_AUTH = "com.weifurry.spotfurry.spotifynative.CLEAR_AUTH"
        const val ACTION_NATIVE_SYNC = "com.weifurry.spotfurry.spotifynative.SYNC"

        const val EXTRA_ACCESS_TOKEN = "access_token"
        const val EXTRA_QUEUE_JSON = "queue_json"
        const val EXTRA_START_INDEX = "start_index"

        private const val EXTRA_PHASE = "native_phase"
        private const val EXTRA_PAIRED = "native_paired"
        private const val EXTRA_TRACK_URI = "native_track_uri"
        private const val EXTRA_TITLE = "native_title"
        private const val EXTRA_ARTIST = "native_artist"
        private const val EXTRA_POSITION_MS = "native_position_ms"
        private const val EXTRA_DURATION_MS = "native_duration_ms"
        private const val EXTRA_QUEUE_INDEX = "native_queue_index"
        private const val EXTRA_QUEUE_SIZE = "native_queue_size"
        private const val EXTRA_DETAIL = "native_detail"

        fun encodeQueueArgs(items: List<NativeTrackItem>, startIndex: Int): Bundle =
            Bundle().apply {
                putString(EXTRA_QUEUE_JSON, Json.encodeToString(items))
                putInt(EXTRA_START_INDEX, startIndex)
            }

        fun NativePlaybackSnapshot.toBundle(): Bundle =
            Bundle().apply {
                putString(EXTRA_PHASE, phase.name)
                putBoolean(EXTRA_PAIRED, paired)
                putString(EXTRA_TRACK_URI, trackUri)
                putString(EXTRA_TITLE, title)
                putString(EXTRA_ARTIST, artist)
                putLong(EXTRA_POSITION_MS, positionMs)
                putLong(EXTRA_DURATION_MS, durationMs)
                putInt(EXTRA_QUEUE_INDEX, queueIndex)
                putInt(EXTRA_QUEUE_SIZE, queueSize)
                putString(EXTRA_DETAIL, detail)
            }

        fun Bundle.toNativeSnapshotOrNull(): NativePlaybackSnapshot? {
            val phaseName = getString(EXTRA_PHASE) ?: return null
            val phase = NativePlaybackPhase.entries.firstOrNull { it.name == phaseName } ?: return null
            return NativePlaybackSnapshot.sample(
                phase = phase,
                paired = getBoolean(EXTRA_PAIRED, false),
                trackUri = getString(EXTRA_TRACK_URI).orEmpty(),
                title = getString(EXTRA_TITLE).orEmpty(),
                artist = getString(EXTRA_ARTIST).orEmpty(),
                positionMs = getLong(EXTRA_POSITION_MS, 0L),
                durationMs = getLong(EXTRA_DURATION_MS, 0L),
                queueIndex = getInt(EXTRA_QUEUE_INDEX, -1),
                queueSize = getInt(EXTRA_QUEUE_SIZE, 0),
                detail = getString(EXTRA_DETAIL).orEmpty()
            )
        }
    }
}

internal fun formatNativeLibrespotError(raw: String?): String {
    val text = raw?.trim().orEmpty()
    if (text.startsWith("NON_PREMIUM:")) {
        val accountType = text.removePrefix("NON_PREMIUM:").trim().ifBlank { "free" }
        return "当前账号为免费账号（$accountType），librespot 仅支持 Spotify Premium，已安全拦截避免闪退。"
    }
    return when {
        text.isEmpty() -> "本机 Spotify 播放失败，请稍后重试"
        text.contains("BadCredentials", ignoreCase = true) ||
            text.contains("PremiumAccountRequired", ignoreCase = true) ->
            "账号认证失败或需要 Spotify Premium 订阅"
        text.contains("dns", ignoreCase = true) ||
            text.contains("connect", ignoreCase = true) ||
            text.contains("timeout", ignoreCase = true) ->
            "连接 Spotify 服务器超时，请检查手表网络"
        else -> text.take(120)
    }
}

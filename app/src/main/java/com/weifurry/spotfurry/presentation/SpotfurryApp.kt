package com.weifurry.spotfurry.presentation

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import androidx.navigation3.runtime.NavKey
import androidx.navigation3.runtime.entryProvider
import androidx.navigation3.runtime.rememberNavBackStack
import androidx.navigation3.ui.NavDisplay
import androidx.wear.compose.material3.AppScaffold
import androidx.wear.compose.navigation3.rememberSwipeDismissableSceneStrategy
import android.widget.Toast
import com.weifurry.spotfurry.presentation.player.applySpotifyPlaybackFailure
import com.weifurry.spotfurry.data.spotify.SpotifySession
import com.weifurry.spotfurry.data.spotify.SpotifySessionException
import com.weifurry.spotfurry.data.spotify.SpotifyLibraryClient
import com.weifurry.spotfurry.data.spotify.spotifyHint
import com.weifurry.spotfurry.data.spotify.READ_PLAYBACK
import com.weifurry.spotfurry.data.spotify.CONTROL_PLAYBACK
import com.weifurry.spotfurry.presentation.routes.SpotifyLibraryRoute
import com.weifurry.spotfurry.presentation.navigation.SpotifyLibraryScreen
import com.weifurry.spotfurry.data.spotify.SpotifyPlaybackClient
import com.weifurry.spotfurry.data.spotify.SpotifyPlaybackSnapshot
import com.weifurry.spotfurry.data.spotify.SpotifyRepeatMode
import com.weifurry.spotfurry.data.spotify.SpotifyTokenStore
import com.weifurry.spotfurry.presentation.navigation.AppleMusicScreen
import com.weifurry.spotfurry.presentation.navigation.AppleMusicPairingScreen
import com.weifurry.spotfurry.presentation.navigation.HomeScreen
import com.weifurry.spotfurry.presentation.navigation.LabToolsScreen
import com.weifurry.spotfurry.presentation.navigation.LibraryScreen
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.weifurry.spotfurry.presentation.navigation.LocalAudioScreen
import com.weifurry.spotfurry.presentation.navigation.SpotifyNativeScreen
import com.weifurry.spotfurry.presentation.navigation.SpotifySoloistScreen
import com.weifurry.spotfurry.presentation.navigation.SpotifyWidevineScreen
import com.weifurry.spotfurry.presentation.routes.LocalAudioRoute
import com.weifurry.spotfurry.presentation.routes.PendingNativePlay
import com.weifurry.spotfurry.presentation.routes.PendingSoloistPlay
import com.weifurry.spotfurry.presentation.routes.PendingWidevinePlay
import com.weifurry.spotfurry.presentation.routes.SpotifyNativeRoute
import com.weifurry.spotfurry.presentation.routes.SpotifySoloistRoute
import com.weifurry.spotfurry.presentation.routes.SpotifyWidevineRoute
import com.weifurry.spotfurry.presentation.navigation.NowPlayingScreen
import com.weifurry.spotfurry.presentation.navigation.QueueScreen
import com.weifurry.spotfurry.presentation.navigation.SpotfurryScreen
import com.weifurry.spotfurry.presentation.navigation.SpotifyAccountScreen
import com.weifurry.spotfurry.presentation.model.RepeatMode
import com.weifurry.spotfurry.presentation.model.Track
import com.weifurry.spotfurry.presentation.navigation.backFrom
import com.weifurry.spotfurry.presentation.navigation.openOnce
import com.weifurry.spotfurry.presentation.player.RemoteCommand
import com.weifurry.spotfurry.presentation.player.RemoteCommandQueue
import com.weifurry.spotfurry.presentation.player.RemoteCommandQueue.Tap
import com.weifurry.spotfurry.presentation.player.blockedBy
import com.weifurry.spotfurry.presentation.player.description
import com.weifurry.spotfurry.presentation.player.SpotfurryState
import com.weifurry.spotfurry.presentation.routes.HomeRoute
import com.weifurry.spotfurry.presentation.routes.AppleMusicPairingRoute
import com.weifurry.spotfurry.presentation.routes.AppleMusicRoute
import com.weifurry.spotfurry.presentation.routes.LabToolsRoute
import com.weifurry.spotfurry.presentation.routes.LibraryRoute
import com.weifurry.spotfurry.presentation.routes.NowPlayingRoute
import com.weifurry.spotfurry.presentation.routes.QueueRoute
import com.weifurry.spotfurry.presentation.routes.SpotifyAccountRoute
import com.weifurry.spotfurry.presentation.theme.SpotfurryTheme
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch

@Composable
internal fun SpotfurryApp() {
    val context = LocalContext.current
    val spotifySession = remember(context) { SpotifySession(SpotifyTokenStore(context)) }
    val libraryClient = remember { SpotifyLibraryClient() }
    val stateSaver = remember(spotifySession) {
        Saver<SpotfurryState, String>(
            save = { it.saveSelection() },
            restore = { SpotfurryState.restoreSelection(it, spotifySession.hasSession()) }
        )
    }
    val appState = rememberSaveable(saver = stateSaver) {
        SpotfurryState.preview().apply {
            if (spotifySession.hasSession()) openSpotifyRemote()
        }
    }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val backStack = rememberNavBackStack(HomeScreen)
    val spotifyPlaybackClient = remember { SpotifyPlaybackClient() }
    val commands = remember(appState) { RemoteCommandQueue() }
    val coroutineScope = rememberCoroutineScope()
    val currentScreen = backStack.lastOrNull()
    var pendingSoloistPlay by remember { mutableStateOf<PendingSoloistPlay?>(null) }
    var pendingNativePlay by remember { mutableStateOf<PendingNativePlay?>(null) }
    var pendingWidevinePlay by remember { mutableStateOf<PendingWidevinePlay?>(null) }

    fun navigateTo(screen: SpotfurryScreen) {
        backStack.openOnce(screen)
    }

    fun inform(message: String) {
        Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
    }

    suspend fun refreshSpotifyPlayback(generation: Int): Boolean {
        if (!appState.acceptsSpotifyResult(generation)) return false
        val read = appState.beginSpotifyRead()
        val result = spotifySession.authorized(READ_PLAYBACK, spotifyPlaybackClient::currentPlayback)
        currentCoroutineContext().ensureActive()
        if (!appState.acceptsSpotifyResult(generation, read)) return false
        var isPlaying = false
        result
            .onSuccess { playback ->
                if (playback == null) {
                    appState.showSpotifyPlaybackNotice(
                        title = "未检测到 Spotify 播放",
                        detail = "请先在 Spotify 里播放一首歌"
                    )
                    return@onSuccess
                }

                if (playback.restricted) {
                    appState.showSpotifyPlaybackNotice(
                        title = "当前设备不支持遥控",
                        detail = "请在 Spotify 中切换播放设备"
                    )
                    return@onSuccess
                }

                appState.syncSpotifyPlayback(
                    track = playback.toTrack(),
                    progress = playback.progress,
                    isPlaying = playback.isPlaying,
                    shuffleEnabled = playback.shuffleEnabled,
                    repeatMode = playback.repeatMode.toRepeatMode(),
                    volumePercent = playback.volumePercent,
                    deviceName = playback.deviceName,
                    positionMs = playback.positionMs,
                    disallowed = playback.disallowed
                )
                isPlaying = playback.isPlaying
            }
            .onFailure { appState.applySpotifyPlaybackFailure(it, inform = ::inform) }

        return isPlaying
    }

    fun dispatch(tap: Tap, preview: () -> Unit) {
        if (!appState.isSpotifyPlayback) {
            preview()
            return
        }
        if (appState.isSpotifyNotice) return
        if (tap.blockedBy(appState)) {
            inform("${tap.description()} · 当前设备或内容不支持")
            return
        }
        val generation = appState.spotifyGeneration
        coroutineScope.launch {
            if (!appState.acceptsSpotifyResult(generation)) return@launch
            if (commands.isStartingTrack(generation)) {
                inform("正在点播，请稍后重试")
                return@launch
            }
            commands.submit(
                state = appState,
                tap = tap,
                send = { action ->
                    spotifySession.authorized(CONTROL_PLAYBACK) { token ->
                        when (action) {
                            is RemoteCommand.Play -> if (action.enabled) {
                                spotifyPlaybackClient.resume(token)
                            } else {
                                spotifyPlaybackClient.pause(token)
                            }
                            RemoteCommand.Next -> spotifyPlaybackClient.skipNext(token)
                            RemoteCommand.Previous -> spotifyPlaybackClient.skipPrevious(token)
                            is RemoteCommand.Volume -> spotifyPlaybackClient.setVolume(token, action.value)
                            is RemoteCommand.Shuffle -> spotifyPlaybackClient.setShuffle(token, action.enabled)
                            is RemoteCommand.Repeat -> spotifyPlaybackClient.setRepeatMode(token, action.value.asSpotifyMode())
                        }
                    }
                },
                refresh = { refreshSpotifyPlayback(generation) },
                failure = { appState.applySpotifyPlaybackFailure(it, tap.description(), ::inform) }
            )
        }
    }

    suspend fun playFromLibrary(uri: String, stillSelected: () -> Boolean) {
        commands.startTrack(
            state = appState,
            isCurrent = { backStack.lastOrNull() == SpotifyLibraryScreen && stillSelected() },
            busy = { inform("上一操作尚未完成，请稍后重试") },
            send = {
                spotifySession.authorized(CONTROL_PLAYBACK) { token -> spotifyPlaybackClient.playTrack(token, uri) }
            },
            complete = { result ->
                result.onFailure { inform("点播 · ${it.spotifyHint()}") }.onSuccess {
                    appState.openSpotifyRemote()
                    backStack.backFrom(SpotifyLibraryScreen)
                    navigateTo(NowPlayingScreen)
                }
            }
        )
    }

    fun togglePlayPause() = dispatch(Tap.PlayPause, appState::togglePlayPause)
    fun skipNext() = dispatch(Tap.Next, appState::skipNext)
    fun skipPrevious() = dispatch(Tap.Previous, appState::skipPrevious)
    fun changeVolume(delta: Int) = dispatch(Tap.Volume(delta)) { appState.changeVolume(delta) }
    fun toggleShuffle() = dispatch(Tap.Shuffle, appState::toggleShuffle)
    fun cycleRepeat() = dispatch(Tap.Repeat, appState::cycleRepeat)

    val showTransport = currentScreen == HomeScreen || currentScreen == NowPlayingScreen || currentScreen == QueueScreen
    val shouldAdvancePreview = showTransport && !appState.isSpotifyPlayback
    LaunchedEffect(lifecycle, appState.isPlaying, appState.currentTrack.id, shouldAdvancePreview) {
        if (!shouldAdvancePreview || !appState.isPlaying) return@LaunchedEffect
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (appState.isPlaying && !appState.isSpotifyPlayback) {
                delay(1_000)
                appState.advancePreviewBySeconds(1)
            }
        }
    }

    val generation = appState.spotifyGeneration
    val pollSpotify = appState.shouldPollSpotify && showTransport
    LaunchedEffect(lifecycle, generation, pollSpotify) {
        if (!pollSpotify) return@LaunchedEffect
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (appState.acceptsSpotifyResult(generation)) {
                if (commands.isBusy(generation)) {
                    delay(500)
                    continue
                }
                val playing = refreshSpotifyPlayback(generation)
                delay(if (playing) SPOTIFY_ACTIVE_POLL_INTERVAL_MS else SPOTIFY_IDLE_POLL_INTERVAL_MS)
            }
        }
    }

    SpotfurryTheme {
        AppScaffold {
            val entryProvider =
                remember(appState, backStack) {
                    entryProvider<NavKey> {
                        entry<HomeScreen> {
                            HomeRoute(
                                state = appState,
                                onTogglePlayPause = ::togglePlayPause,
                                onSkipPrevious = ::skipPrevious,
                                onSkipNext = ::skipNext,
                                onVolumeUp = { changeVolume(5) },
                                onToggleShuffle = ::toggleShuffle,
                                onOpenNowPlaying = { navigateTo(NowPlayingScreen) },
                                onOpenLibrary = { navigateTo(LibraryScreen) },
                                onOpenQueue = { navigateTo(QueueScreen) }
                            )
                        }
                        entry<NowPlayingScreen> {
                            NowPlayingRoute(
                                state = appState,
                                onTogglePlayPause = ::togglePlayPause,
                                onSkipNext = ::skipNext,
                                onSkipPrevious = ::skipPrevious,
                                onToggleShuffle = ::toggleShuffle,
                                onCycleRepeat = ::cycleRepeat,
                                onVolumeChange = ::changeVolume,
                                onOpenQueue = { navigateTo(QueueScreen) },
                                onOpenLibrary = { navigateTo(LibraryScreen) }
                            )
                        }
                        entry<LibraryScreen> {
                            LibraryRoute(
                                onOpenNowPlaying = { navigateTo(NowPlayingScreen) },
                                onOpenSpotifyLibrary = { navigateTo(SpotifyLibraryScreen) },
                                onOpenSpotifySoloist = { navigateTo(SpotifySoloistScreen) },
                                onOpenSpotifyNative = { navigateTo(SpotifyNativeScreen) },
                                onOpenSpotifyWidevine = { navigateTo(SpotifyWidevineScreen) },
                                onOpenSpotifyAccount = { navigateTo(SpotifyAccountScreen) },
                                onOpenLabTools = { navigateTo(LabToolsScreen) }
                            )
                        }
                        entry<LabToolsScreen> {
                            LabToolsRoute(
                                state = appState,
                                onOpenLocalAudio = { navigateTo(LocalAudioScreen) },
                                onOpenAppleMusic = { navigateTo(AppleMusicScreen) },
                                onQueueLoaded = { playlist ->
                                    appState.loadPlaylist(playlist)
                                    navigateTo(NowPlayingScreen)
                                },
                                onBack = { backStack.backFrom(LabToolsScreen) }
                            )
                        }
                        entry<LocalAudioScreen> {
                            LocalAudioRoute(onBack = { backStack.backFrom(LocalAudioScreen) })
                        }
                        entry<SpotifySoloistScreen> {
                            SpotifySoloistRoute(
                                pendingPlay = pendingSoloistPlay,
                                onPendingPlayConsumed = { pendingSoloistPlay = null },
                                onOpenSpotifyLibrary = { navigateTo(SpotifyLibraryScreen) },
                                onBack = { backStack.backFrom(SpotifySoloistScreen) }
                            )
                        }
                        entry<SpotifyNativeScreen> {
                            SpotifyNativeRoute(
                                pendingPlay = pendingNativePlay,
                                onPendingPlayConsumed = { pendingNativePlay = null },
                                onOpenSpotifyLibrary = { navigateTo(SpotifyLibraryScreen) },
                                onBack = { backStack.backFrom(SpotifyNativeScreen) }
                            )
                        }
                        entry<SpotifyWidevineScreen> {
                            SpotifyWidevineRoute(
                                pendingPlay = pendingWidevinePlay,
                                onPendingPlayConsumed = { pendingWidevinePlay = null },
                                onOpenSpotifyLibrary = { navigateTo(SpotifyLibraryScreen) },
                                onBack = { backStack.backFrom(SpotifyWidevineScreen) }
                            )
                        }
                        entry<QueueScreen> {
                            QueueRoute(
                                state = appState,
                                onSkipNext = ::skipNext,
                                onSelectTrack = { track ->
                                    appState.selectQueueItem(track)
                                    navigateTo(NowPlayingScreen)
                                }
                            )
                        }
                        entry<AppleMusicScreen> {
                            AppleMusicRoute(
                                onOpenLibrary = { backStack.backFrom(AppleMusicScreen) },
                                onOpenPairingLogin = { navigateTo(AppleMusicPairingScreen) }
                            )
                        }
                        entry<AppleMusicPairingScreen> {
                            AppleMusicPairingRoute(
                                onBack = { backStack.backFrom(AppleMusicPairingScreen) }
                            )
                        }
                        entry<SpotifyLibraryScreen> {
                            SpotifyLibraryRoute(
                                session = spotifySession,
                                client = libraryClient,
                                onBack = { backStack.backFrom(SpotifyLibraryScreen) },
                                onAccount = {
                                    backStack.backFrom(SpotifyLibraryScreen)
                                    navigateTo(SpotifyAccountScreen)
                                },
                                onPlayRemote = ::playFromLibrary,
                                onPlaySoloist = { items, startIndex ->
                                    pendingSoloistPlay = PendingSoloistPlay(items, startIndex)
                                    navigateTo(SpotifySoloistScreen)
                                },
                                onPlayNative = { items, startIndex ->
                                    pendingNativePlay = PendingNativePlay(items, startIndex)
                                    navigateTo(SpotifyNativeScreen)
                                },
                                onPlayWidevine = { items, startIndex ->
                                    pendingWidevinePlay = PendingWidevinePlay(items, startIndex)
                                    navigateTo(SpotifyWidevineScreen)
                                }
                            )
                        }
                        entry<SpotifyAccountScreen> {
                            SpotifyAccountRoute(
                                account = spotifySession,
                                onUseRemote = {
                                    if (backStack.lastOrNull() == SpotifyAccountScreen) {
                                        appState.openSpotifyRemote()
                                        backStack.removeLastOrNull()
                                        navigateTo(NowPlayingScreen)
                                    }
                                },
                                onDisconnect = {
                                    if (backStack.lastOrNull() == SpotifyAccountScreen) {
                                        try {
                                            spotifySession.clear()
                                            appState.disconnectSpotify("Spotify 已退出")
                                            backStack.removeLastOrNull()
                                        } catch (_: SpotifySessionException) {
                                            inform("无法清除登录，请稍后重试")
                                        }
                                    }
                                },
                                onBack = { backStack.backFrom(SpotifyAccountScreen) }
                            )
                        }
                    }
                }

            val swipeDismissableSceneStrategy = rememberSwipeDismissableSceneStrategy<NavKey>()

            NavDisplay(
                backStack = backStack,
                entryProvider = entryProvider,
                sceneStrategies = listOf(swipeDismissableSceneStrategy)
            )
        }
    }
}

private fun SpotifyPlaybackSnapshot.toTrack(): Track =
    Track(
        id = id,
        title = title,
        artist = artist,
        durationSeconds = durationSeconds
    )

private fun SpotifyRepeatMode.toRepeatMode(): RepeatMode =
    when (this) {
        SpotifyRepeatMode.Off -> RepeatMode.Off
        SpotifyRepeatMode.Context -> RepeatMode.Queue
        SpotifyRepeatMode.Track -> RepeatMode.Track
    }

private fun RepeatMode.asSpotifyMode(): SpotifyRepeatMode =
    when (this) {
        RepeatMode.Off -> SpotifyRepeatMode.Off
        RepeatMode.Queue -> SpotifyRepeatMode.Context
        RepeatMode.Track -> SpotifyRepeatMode.Track
    }

private const val SPOTIFY_ACTIVE_POLL_INTERVAL_MS = 5_000L
private const val SPOTIFY_IDLE_POLL_INTERVAL_MS = 10_000L

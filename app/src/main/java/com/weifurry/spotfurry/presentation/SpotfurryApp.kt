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
import com.weifurry.spotfurry.data.spotify.SpotifyApiException
import com.weifurry.spotfurry.data.spotify.SpotifyPlaybackClient
import com.weifurry.spotfurry.data.spotify.SpotifyPlaybackSnapshot
import com.weifurry.spotfurry.data.spotify.SpotifyRepeatMode
import com.weifurry.spotfurry.data.spotify.SpotifyTokenStore
import com.weifurry.spotfurry.presentation.navigation.AppleMusicScreen
import com.weifurry.spotfurry.presentation.navigation.AppleMusicPairingScreen
import com.weifurry.spotfurry.presentation.navigation.HomeScreen
import com.weifurry.spotfurry.presentation.navigation.LibraryScreen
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
import com.weifurry.spotfurry.presentation.player.SpotfurryState
import com.weifurry.spotfurry.presentation.routes.HomeRoute
import com.weifurry.spotfurry.presentation.routes.AppleMusicPairingRoute
import com.weifurry.spotfurry.presentation.routes.AppleMusicRoute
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
    val spotifyTokenStore = remember(context) { SpotifyTokenStore(context) }
    val stateSaver = remember(spotifyTokenStore) {
        Saver<SpotfurryState, String>(
            save = { it.saveSelection() },
            restore = { SpotfurryState.restoreSelection(it, spotifyTokenStore.validAccessToken().isNotBlank()) }
        )
    }
    val appState = rememberSaveable(saver = stateSaver) {
        SpotfurryState.preview().apply {
            if (spotifyTokenStore.validAccessToken().isNotBlank()) openSpotifyRemote()
        }
    }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val backStack = rememberNavBackStack(HomeScreen)
    val spotifyPlaybackClient = remember { SpotifyPlaybackClient() }
    val commands = remember(appState) { RemoteCommandQueue() }
    val coroutineScope = rememberCoroutineScope()
    val currentScreen = backStack.lastOrNull()

    fun navigateTo(screen: SpotfurryScreen) {
        backStack.openOnce(screen)
    }

    fun disconnectSpotify(title: String) {
        spotifyTokenStore.clear()
        appState.disconnectSpotify(title)
    }

    fun applySpotifyPlaybackFailure(error: Throwable) {
        val apiException = error.spotifyApiException()
        when (apiException?.statusCode) {
            HTTP_UNAUTHORIZED -> {
                disconnectSpotify("Spotify 登录已过期")
            }

            429 -> {
                appState.suspendSpotify(
                    title = "Spotify 暂时限制请求",
                    detail = "请稍后再进入遥控"
                )
            }

            HTTP_FORBIDDEN -> {
                appState.suspendSpotify(
                    title = "Spotify 权限不足",
                    detail = "请检查账号权限或播放设备"
                )
            }

            HTTP_NO_ACTIVE_DEVICE -> {
                appState.showSpotifyPlaybackNotice(
                    title = "没有可用播放设备",
                    detail = "请先在 Spotify 里选择一个播放设备"
                )
            }

            else -> {
                appState.showSpotifyPlaybackNotice(
                    title = "无法读取 Spotify",
                    detail = "请检查网络后重试"
                )
            }
        }
    }

    suspend fun refreshSpotifyPlayback(generation: Int): Boolean {
        if (!appState.acceptsSpotifyResult(generation)) return false
        val accessToken = spotifyTokenStore.validAccessToken()
        if (accessToken.isBlank()) {
            disconnectSpotify("Spotify 登录已过期")
            return false
        }
        val read = appState.beginSpotifyRead()
        val result = spotifyPlaybackClient.currentPlayback(accessToken)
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
                    positionMs = playback.positionMs
                )
                isPlaying = playback.isPlaying
            }
            .onFailure(::applySpotifyPlaybackFailure)

        return isPlaying
    }

    fun dispatch(tap: Tap, preview: () -> Unit) {
        if (!appState.isSpotifyPlayback) {
            preview()
            return
        }
        if (appState.isSpotifyNotice) return
        val generation = appState.spotifyGeneration
        coroutineScope.launch {
            if (!appState.acceptsSpotifyResult(generation)) return@launch
            commands.submit(
                state = appState,
                tap = tap,
                send = { action ->
                    val token = spotifyTokenStore.validAccessToken()
                    if (token.isBlank()) {
                        Result.failure(SpotifyApiException(HTTP_UNAUTHORIZED))
                    } else {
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
                failure = ::applySpotifyPlaybackFailure
            )
        }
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
                                state = appState,
                                onOpenNowPlaying = { navigateTo(NowPlayingScreen) },
                                onOpenAppleMusic = { navigateTo(AppleMusicScreen) },
                                onOpenSpotifyAccount = {
                                    navigateTo(SpotifyAccountScreen)
                                },
                                onQueueLoaded = { playlist ->
                                    appState.loadPlaylist(playlist)
                                    navigateTo(NowPlayingScreen)
                                }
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
                        entry<SpotifyAccountScreen> {
                            SpotifyAccountRoute(
                                tokenStore = spotifyTokenStore,
                                onUseRemote = {
                                    if (backStack.lastOrNull() == SpotifyAccountScreen) {
                                        appState.openSpotifyRemote()
                                        backStack.removeLastOrNull()
                                        navigateTo(NowPlayingScreen)
                                    }
                                },
                                onDisconnect = {
                                    if (backStack.lastOrNull() == SpotifyAccountScreen) {
                                        disconnectSpotify("Spotify 已退出")
                                        backStack.removeLastOrNull()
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

private fun Throwable.spotifyApiException(): SpotifyApiException? {
    var current: Throwable? = this
    while (current != null) {
        if (current is SpotifyApiException) {
            return current
        }
        current = current.cause
    }
    return null
}

private const val SPOTIFY_ACTIVE_POLL_INTERVAL_MS = 5_000L
private const val SPOTIFY_IDLE_POLL_INTERVAL_MS = 10_000L
private const val HTTP_UNAUTHORIZED = 401
private const val HTTP_FORBIDDEN = 403
private const val HTTP_NO_ACTIVE_DEVICE = 404

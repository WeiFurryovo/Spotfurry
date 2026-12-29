package com.weifurry.spotfurry.presentation

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.weifurry.spotfurry.playback.watchPlayback
import com.weifurry.spotfurry.playback.Access
import com.weifurry.spotfurry.playback.RemoteDevice
import com.weifurry.spotfurry.playback.playbackAccess
import com.weifurry.spotfurry.playback.AuthorizedSpotifyPlayer
import com.weifurry.spotfurry.playback.SpotifySelection
import com.weifurry.spotfurry.playback.SpotifyTrackRouter
import com.weifurry.spotfurry.playback.playbackPlan
import com.weifurry.spotfurry.presentation.components.clearSpotifyCovers
import com.weifurry.spotfurry.presentation.player.rememberInteractive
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
import com.weifurry.spotfurry.playplay.AndroidPlayPlayDesktopStore
import com.weifurry.spotfurry.playplay.PlayPlayDesktopClient
import com.weifurry.spotfurry.playplay.PlayPlayLibraryClient
import com.weifurry.spotfurry.playplay.PlayPlayStateBus
import com.weifurry.spotfurry.playplay.PlayPlayWatchPlayer
import com.weifurry.spotfurry.presentation.navigation.PlayPlaySettingsScreen
import com.weifurry.spotfurry.presentation.routes.PlayPlaySettingsRoute
import com.weifurry.spotfurry.presentation.routes.SpotifyLibraryRoute
import com.weifurry.spotfurry.presentation.routes.SpotifyWidevineRoute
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
import com.weifurry.spotfurry.data.spotify.SpotifyLibrarySource
import com.weifurry.spotfurry.presentation.navigation.SettingsScreen
import com.weifurry.spotfurry.presentation.routes.SettingsRoute
import com.weifurry.spotfurry.presentation.routes.HomeRoute
import com.weifurry.spotfurry.presentation.navigation.LocalDocumentScreen
import com.weifurry.spotfurry.presentation.routes.LocalDocumentRoute
import com.weifurry.spotfurry.presentation.navigation.LocalAudioScreen
import com.weifurry.spotfurry.presentation.navigation.SpotifyNativeScreen
import com.weifurry.spotfurry.presentation.navigation.SpotifySoloistScreen
import com.weifurry.spotfurry.presentation.navigation.SpotifyWidevineScreen
import com.weifurry.spotfurry.presentation.routes.LocalAudioRoute
import com.weifurry.spotfurry.presentation.navigation.OnlineAudioScreen
import com.weifurry.spotfurry.presentation.routes.OnlineAudioRoute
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
import com.weifurry.spotfurry.presentation.routes.AppleMusicPairingRoute
import com.weifurry.spotfurry.presentation.routes.AppleMusicRoute
import com.weifurry.spotfurry.presentation.routes.LabToolsRoute
import com.weifurry.spotfurry.presentation.routes.LibraryRoute
import com.weifurry.spotfurry.presentation.routes.NowPlayingRoute
import com.weifurry.spotfurry.presentation.routes.RetiredSourceRoute
import com.weifurry.spotfurry.presentation.routes.QueueRoute
import com.weifurry.spotfurry.presentation.routes.SpotifyAccountRoute
import com.weifurry.spotfurry.presentation.theme.SpotfurryTheme
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch

@Composable
internal fun SpotfurryApp(authorizedPlayer: AuthorizedSpotifyPlayer? = null) {
    val context = LocalContext.current
    val spotifySession = remember(context) { SpotifySession(SpotifyTokenStore(context)) }
    val playPlayStore = remember(context) { AndroidPlayPlayDesktopStore(context) }
    val playPlayClient = remember(playPlayStore) { PlayPlayDesktopClient(playPlayStore) }
    val playPlayLibrary = remember(playPlayClient) { PlayPlayLibraryClient(playPlayClient) }
    val playPlayPlayer = remember(context, playPlayStore) { PlayPlayWatchPlayer(context, playPlayStore) }
    LaunchedEffect(playPlayStore) { PlayPlayStateBus.sync(playPlayStore) }
    val effectivePlayer = authorizedPlayer ?: playPlayPlayer
    val libraryClient = remember(playPlayLibrary) { SpotifyLibraryClient(playPlayLibrary) }
    val trackRouter = remember(spotifySession, effectivePlayer) {
        SpotifyTrackRouter(spotifySession::accountGeneration, spotifySession::playbackAccess, watchPlayback, effectivePlayer)
    }
    val stateSaver = remember(spotifySession) {
        Saver<SpotfurryState, String>(
            save = { it.saveSelection() },
            restore = { SpotfurryState.restoreSelection(it, spotifySession.hasSession()) }
        )
    }
    val appState = rememberSaveable(saver = stateSaver) {
        SpotfurryState.initial(spotifySession.hasSession())
    }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    // Restore player-first stacks, not the previous version's browse-first stack.
    val backStack = androidx.compose.runtime.key(NowPlayingScreen) {
        rememberNavBackStack(NowPlayingScreen)
    }
    val spotifyPlaybackClient = remember { SpotifyPlaybackClient() }
    val commands = remember(appState) { RemoteCommandQueue { watchPlayback.remoteEpoch } }
    val coroutineScope = rememberCoroutineScope()
    val currentScreen = backStack.lastOrNull()
    val interactive by androidx.compose.runtime.rememberUpdatedState(rememberInteractive())
    val live by watchPlayback.active.collectAsStateWithLifecycle()
    fun navigateTo(screen: SpotfurryScreen) {
        backStack.openOnce(screen)
    }

    // Do not put account-specific playlists, names or URLs in saved navigation state.
    val account by spotifySession.accountChanges.collectAsStateWithLifecycle()
    var shelf by remember(spotifySession) { mutableStateOf<Pair<Long, SpotifyLibrarySource>?>(null) }
    var watchSelection by remember(spotifySession) { mutableStateOf<SpotifySelection?>(null) }
    LaunchedEffect(account) {
        if (shelf?.first != account) shelf = null
        if (watchSelection?.account != account) watchSelection = null
    }
    fun openShelf(source: SpotifyLibrarySource) {
        if (backStack.lastOrNull() == SpotifyLibraryScreen) return
        shelf = spotifySession.accountGeneration() to source
        navigateTo(SpotifyLibraryScreen)
    }

    fun inform(message: String) {
        Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
    }

    suspend fun refreshSpotifyPlayback(generation: Int): Boolean {
        val ticket = watchPlayback.remoteEpoch ?: return false
        if (!appState.acceptsSpotifyResult(generation) || !interactive) return false
        val read = appState.beginSpotifyRead()
        val result = spotifySession.authorized(READ_PLAYBACK, spotifyPlaybackClient::currentPlayback)
        currentCoroutineContext().ensureActive()
        if (!appState.acceptsSpotifyResult(generation, read) || ticket != watchPlayback.remoteEpoch || !interactive) return false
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

                val canControl = spotifySession.playbackAccess() == Access.GRANTED && playback.target != null
                appState.syncSpotifyPlayback(
                    track = playback.toTrack(),
                    progress = playback.progress,
                    isPlaying = playback.isPlaying,
                    shuffleEnabled = playback.shuffleEnabled,
                    repeatMode = playback.repeatMode.toRepeatMode(),
                    volumePercent = playback.volumePercent.takeIf { canControl },
                    controlAllowed = canControl,
                    target = playback.target,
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
        val ticket = watchPlayback.remoteEpoch ?: return
        if (!appState.isSpotifyPlayback) {
            preview()
            return
        }
        if (appState.isSpotifyNotice || !appState.controlAllowed || !interactive) return
        val target = appState.remoteTarget ?: return
        if (tap.blockedBy(appState)) {
            inform("${tap.description()} · 当前设备或内容不支持")
            return
        }
        val generation = appState.spotifyGeneration
        coroutineScope.launch {
            if (ticket != watchPlayback.remoteEpoch || !appState.acceptsSpotifyResult(generation)) return@launch
            if (commands.isStartingTrack(generation)) {
                inform("正在点播，请稍后重试")
                return@launch
            }
            commands.submit(
                state = appState,
                tap = tap,
                send = { action ->
                    spotifySession.authorized(CONTROL_PLAYBACK) { token ->
                        if (ticket != watchPlayback.remoteEpoch || !appState.acceptsSpotifyResult(generation) ||
                            appState.remoteTarget?.id != target.id || !interactive || !appState.controlAllowed || spotifySession.playbackAccess() != Access.GRANTED
                        ) return@authorized Result.failure(SpotifySessionException("CHANGED"))
                        when (action) {
                            is RemoteCommand.Play -> if (action.enabled) {
                                spotifyPlaybackClient.resume(token, target)
                            } else {
                                spotifyPlaybackClient.pause(token, target)
                            }
                            RemoteCommand.Next -> spotifyPlaybackClient.skipNext(token, target)
                            RemoteCommand.Previous -> spotifyPlaybackClient.skipPrevious(token, target)
                            is RemoteCommand.Volume -> spotifyPlaybackClient.setVolume(token, target, action.value)
                            is RemoteCommand.Shuffle -> spotifyPlaybackClient.setShuffle(token, target, action.enabled)
                            is RemoteCommand.Repeat -> spotifyPlaybackClient.setRepeatMode(token, target, action.value.asSpotifyMode())
                        }
                    }
                },
                refresh = { refreshSpotifyPlayback(generation) },
                failure = { appState.applySpotifyPlaybackFailure(it, tap.description(), ::inform) }
            )
        }
    }

    fun canLeaveWatch(): Boolean {
        if (watchPlayback.active.value == null) return true
        inform("请先在播放器停止当前本机会话")
        return false
    }

    fun playOnWatch(selection: SpotifySelection, stillSelected: () -> Boolean) {
        if (commands.isBusy(appState.spotifyGeneration)) return inform("上一操作尚未完成，请稍后重试")
        playPlayPlayer.rememberMetadata(
            selection.song.id,
            selection.song.name,
            selection.song.artists.ifBlank { "Spotify" }
        )
        val accepted = trackRouter.requestOnWatch(selection) {
            interactive && stillSelected() && backStack.lastOrNull() == SpotifyLibraryScreen
        }
        // Only actual playback events may switch the now-playing view to a watch source.
        if (accepted) {
            watchSelection = selection
            backStack.backFrom(SpotifyLibraryScreen)
            navigateTo(NowPlayingScreen)
        } else {
            inform("无法开始本机播放，未向其他设备发送指令")
        }
    }

    suspend fun playFromLibrary(selection: SpotifySelection, target: RemoteDevice, stillSelected: () -> Boolean) {
        if (!canLeaveWatch()) return
        val ticket = watchPlayback.remoteEpoch ?: return
        fun current() = interactive && watchPlayback.remoteEpoch == ticket && stillSelected() &&
            selection.account == spotifySession.accountGeneration() &&
            backStack.lastOrNull() == SpotifyLibraryScreen && spotifySession.playbackAccess() == Access.GRANTED
        commands.startTrack(
            state = appState,
            isCurrent = ::current,
            busy = { inform("上一操作尚未完成，请稍后重试") },
            send = {
                trackRouter.requestRemote(selection, target, ::current, checkDevice = {
                    spotifySession.authorized(READ_PLAYBACK, spotifyPlaybackClient::checkDevice)
                }) { uri, confirmed, valid ->
                    spotifySession.authorized(CONTROL_PLAYBACK) { token ->
                        if (!valid()) Result.failure(SpotifySessionException("CHANGED"))
                        else spotifyPlaybackClient.playTrack(token, uri, confirmed)
                    }
                }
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
    val plan = playbackPlan(live != null, appState.isSpotifyPlayback, appState.queue.isNotEmpty(), showTransport, interactive)
    val shouldAdvancePreview = plan.tickDemo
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
    val pollSpotify = appState.shouldPollSpotify && plan.pollRemote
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
                remember(appState, backStack, trackRouter) {
                    val sharedPlayer: @Composable () -> Unit = {
                        val session = live
                        if (session != null) {
                            LocalAudioRoute(
                                onBack = { navigateTo(LibraryScreen) },
                                interactive = interactive,
                                fromHome = true,
                                onBrowse = { navigateTo(HomeScreen) },
                                coverUrl = watchSelection?.takeIf { it.account == account }?.song
                                    ?.takeIf { song ->
                                        session.source == com.weifurry.spotfurry.playback.WatchSource.PLAYPLAY &&
                                            session.track.title == song.name &&
                                            session.track.artist == song.artists.ifBlank { "Spotify" }
                                    }?.coverUrl
                            )
                        } else NowPlayingRoute(
                            state = appState,
                            onTogglePlayPause = ::togglePlayPause,
                            onSkipNext = ::skipNext,
                            onSkipPrevious = ::skipPrevious,
                            onToggleShuffle = ::toggleShuffle,
                            onCycleRepeat = ::cycleRepeat,
                            onExitDemo = { appState.leaveDemo(spotifySession.hasSession()) },
                            onVolumeChange = ::changeVolume,
                            onOpenQueue = { navigateTo(QueueScreen) },
                            onBrowse = { navigateTo(HomeScreen) },
                            onOpenLibrary = { navigateTo(LibraryScreen) },
                            onSettings = { navigateTo(SettingsScreen) }
                        )
                    }
                    entryProvider<NavKey> {
                        entry<HomeScreen> {
                            HomeRoute(
                                session = spotifySession, client = libraryClient,
                                onLibrary = { navigateTo(LibraryScreen) },
                                onSettings = { navigateTo(SettingsScreen) },
                                onPlayer = { navigateTo(NowPlayingScreen) },
                                onOpen = ::openShelf,
                                playingTitle = live?.track?.title ?: appState.currentTrack.title.takeIf {
                                    appState.queue.isNotEmpty() && !appState.isSpotifyNotice
                                }
                            )
                        }
                        entry<NowPlayingScreen> { sharedPlayer() }
                        entry<LibraryScreen> {
                            LibraryRoute(
                                onOpenNowPlaying = { navigateTo(NowPlayingScreen) },
                                onOpenSpotifyLibrary = { openShelf(SpotifyLibrarySource.Playlists) },
                                onOpenLiked = { openShelf(SpotifyLibrarySource.LikedSongs) },
                                onOpenLocalFile = { navigateTo(LocalDocumentScreen) },
                                onOpenOnlineAudio = { navigateTo(OnlineAudioScreen) },
                                onSettings = { navigateTo(SettingsScreen) }
                            )
                        }
                        entry<SettingsScreen> {
                            SettingsRoute(
                                session = spotifySession,
                                onOpenSpotifyAccount = { navigateTo(SpotifyAccountScreen) },
                                onOpenPlayPlaySettings = { navigateTo(PlayPlaySettingsScreen) },
                                onOpenLocalFile = { navigateTo(LocalDocumentScreen) },
                                onOpenLabTools = { navigateTo(LabToolsScreen) }
                            )
                        }
                        entry<PlayPlaySettingsScreen> {
                            PlayPlaySettingsRoute(
                                account = spotifySession,
                                onBack = { backStack.backFrom(PlayPlaySettingsScreen) }
                            )
                        }
                        entry<OnlineAudioScreen> {
                            OnlineAudioRoute(
                                interactive = interactive,
                                onBack = { backStack.backFrom(OnlineAudioScreen) },
                                onPlayer = { navigateTo(NowPlayingScreen) },
                                onWidevine = { navigateTo(SpotifyWidevineScreen) }
                            )
                        }
                        entry<LabToolsScreen> {
                            LabToolsRoute(
                                state = appState,
                                onOpenLocalAudio = { navigateTo(if (live == null) LocalAudioScreen else NowPlayingScreen) },
                                onOpenAppleMusic = { navigateTo(AppleMusicScreen) },
                                onOpenWidevine = { navigateTo(SpotifyWidevineScreen) },
                                onQueueLoaded = { playlist ->
                                    if (canLeaveWatch()) {
                                        appState.loadPlaylist(playlist)
                                        navigateTo(NowPlayingScreen)
                                    }
                                },
                                onBack = { backStack.backFrom(LabToolsScreen) }
                            )
                        }
                        entry<LocalDocumentScreen> {
                            LocalDocumentRoute(interactive, { backStack.backFrom(LocalDocumentScreen) }, { navigateTo(NowPlayingScreen) })
                        }
                        entry<LocalAudioScreen> {
                            LocalAudioRoute(onBack = { backStack.backFrom(LocalAudioScreen) }, interactive = interactive)
                        }
                        entry<SpotifyWidevineScreen> {
                            SpotifyWidevineRoute(
                                session = spotifySession,
                                interactive = interactive,
                                onBack = { backStack.backFrom(SpotifyWidevineScreen) },
                                onPlayer = { navigateTo(NowPlayingScreen) }
                            )
                        }
                        // Restored destinations from #74 must never launch a retired source.
                        entry<SpotifySoloistScreen> { RetiredSourceRoute { navigateTo(LibraryScreen) } }
                        entry<SpotifyNativeScreen> { RetiredSourceRoute { navigateTo(LibraryScreen) } }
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
                                initialSource = shelf?.takeIf { it.first == account }?.second ?: SpotifyLibrarySource.Playlists,
                                playingUrl = appState.currentTrack.webUrl.takeIf { live == null && !appState.isSpotifyNotice },
                                session = spotifySession,
                                client = libraryClient,
                                onBack = { backStack.backFrom(SpotifyLibraryScreen) },
                                onAccount = {
                                    backStack.backFrom(SpotifyLibraryScreen)
                                    navigateTo(SpotifyAccountScreen)
                                },
                                onPlayPlaySettings = {
                                    backStack.backFrom(SpotifyLibraryScreen)
                                    navigateTo(PlayPlaySettingsScreen)
                                },
                                playbackClient = spotifyPlaybackClient,
                                interactive = interactive,
                                router = trackRouter,
                                onPlayOnWatch = ::playOnWatch,
                                onPlayRemote = ::playFromLibrary
                            )
                        }
                        entry<SpotifyAccountScreen> {
                            SpotifyAccountRoute(
                                account = spotifySession,
                                onUseRemote = {
                                    if (backStack.lastOrNull() == SpotifyAccountScreen) {
                                        clearSpotifyCovers()
                                        appState.openSpotifyRemote()
                                        if (live != null) inform("遥控已就绪，停止本机播放后显示")
                                        backStack.removeLastOrNull()
                                        navigateTo(NowPlayingScreen)
                                    }
                                },
                                onDisconnect = {
                                    if (backStack.lastOrNull() == SpotifyAccountScreen) {
                                        try {
                                            spotifySession.clear()
                                            runCatching { playPlayStore.clearCredentials() }
                                            clearSpotifyCovers()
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
        durationSeconds = durationSeconds,
        coverUrl = coverUrl,
        webUrl = webUrl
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

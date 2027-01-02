@file:OptIn(com.google.android.horologist.annotations.ExperimentalHorologistApi::class)

package com.weifurry.spotfurry.presentation

import androidx.activity.compose.BackHandler
import androidx.wear.compose.foundation.pager.rememberPagerState
import com.google.android.horologist.compose.pager.VerticalPagerScreen
import com.weifurry.spotfurry.playback.SleepTimerState
import com.weifurry.spotfurry.playback.WatchPhase
import com.weifurry.spotfurry.playback.WatchStartResult
import com.weifurry.spotfurry.playback.WatchSource
import com.weifurry.spotfurry.playback.watchSleepTimer
import com.weifurry.spotfurry.connect.ConnectObserver
import com.weifurry.spotfurry.connect.DesktopConnectTransport
import com.weifurry.spotfurry.data.spotify.LibraryBinding
import com.weifurry.spotfurry.data.spotify.LibraryOrigin
import com.weifurry.spotfurry.presentation.player.desktopOwner
import com.weifurry.spotfurry.presentation.player.rememberDesktopRemote
import com.weifurry.spotfurry.presentation.routes.rememberConnectQueue
import com.weifurry.spotfurry.presentation.routes.rememberUpcoming
import com.weifurry.spotfurry.presentation.routes.rememberLocalSaveActions
import com.weifurry.spotfurry.presentation.routes.rememberSaveActions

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
import com.weifurry.spotfurry.playback.QueueFeed
import com.weifurry.spotfurry.playback.QueuePageLoader
import com.weifurry.spotfurry.playback.QueuePorts
import com.weifurry.spotfurry.playback.WatchQueuePage
import com.weifurry.spotfurry.playback.collectionSeed
import com.weifurry.spotfurry.data.spotify.SpotifyLibraryQuery
import com.weifurry.spotfurry.playback.playbackPlan
import com.weifurry.spotfurry.presentation.components.FullCoverScreen
import com.weifurry.spotfurry.presentation.components.clearSpotifyCovers
import com.weifurry.spotfurry.presentation.components.rememberLocalRotaryVolume
import com.weifurry.spotfurry.presentation.player.PAGER_PAGE_COVER
import com.weifurry.spotfurry.presentation.player.PAGER_PAGE_HOME
import com.weifurry.spotfurry.presentation.player.PAGER_PAGE_PLAYER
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
import com.weifurry.spotfurry.playplay.libraryRevision
import com.weifurry.spotfurry.playplay.PlayPlayWatchPlayer
import com.weifurry.spotfurry.presentation.navigation.AudioQualityScreen
import com.weifurry.spotfurry.presentation.navigation.PlayPlaySettingsScreen
import com.weifurry.spotfurry.presentation.routes.AudioQualityRoute
import com.weifurry.spotfurry.presentation.routes.PlayPlaySettingsRoute
import com.weifurry.spotfurry.presentation.routes.SearchSource
import com.weifurry.spotfurry.presentation.routes.SpotifyLibraryRoute
import com.weifurry.spotfurry.presentation.routes.SpotifyWidevineRoute
import com.weifurry.spotfurry.presentation.navigation.SpotifyLibraryScreen
import com.weifurry.spotfurry.data.spotify.SpotifyPlaybackClient
import com.weifurry.spotfurry.presentation.player.refreshRemotePlayback
import com.weifurry.spotfurry.presentation.player.remoteTransportVisible
import com.weifurry.spotfurry.data.spotify.SpotifyRepeatMode
import com.weifurry.spotfurry.data.spotify.SpotifyTokenStore
import com.weifurry.spotfurry.presentation.navigation.AppleMusicScreen
import com.weifurry.spotfurry.presentation.navigation.AppleMusicPairingScreen
import com.weifurry.spotfurry.presentation.navigation.LabToolsScreen
import com.weifurry.spotfurry.presentation.navigation.LibraryScreen
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.weifurry.spotfurry.data.spotify.SpotifyLibraryAlbum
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
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Use exactly the same metadata sources as the picker. No UI or account data in saved state. */
internal fun queueLoader(
    session: SpotifySession, library: SpotifyLibraryClient
): QueuePageLoader = { feed, offset, current ->
    check(current())
    when (feed) {
        is QueueFeed.Library -> {
            val query = SpotifyLibraryQuery(feed.source, offset, checkNotNull(feed.binding))
            WatchQueuePage.library(query, library.load(session, query, current).getOrThrow())
        }
        is QueueFeed.Search -> {
            val results = library.searchTracks(session, feed.term, offset, feed.liked,
                checkNotNull(feed.binding), current).getOrThrow()
            WatchQueuePage.search(feed.term, feed.liked, offset, results)
        }
        is QueueFeed.Single -> error("Single item has no other pages")
    }
}

@Composable
internal fun SpotfurryApp(authorizedPlayer: AuthorizedSpotifyPlayer? = null) {
    val context = LocalContext.current
    val spotifySession = remember(context) { SpotifySession(SpotifyTokenStore(context)) }
    val playPlayStore = remember(context) { AndroidPlayPlayDesktopStore(context) }
    val playPlayClient = remember(playPlayStore) { PlayPlayDesktopClient(playPlayStore) }
    val playPlayLibrary = remember(playPlayClient) { PlayPlayLibraryClient(playPlayClient) }
    val playPlayPlayer = remember(context, playPlayStore) { PlayPlayWatchPlayer(context, playPlayStore) }
    LaunchedEffect(playPlayStore) {
        if (PlayPlayStateBus.flow.value.revision == 0L) PlayPlayStateBus.sync(playPlayStore)
    }
    val effectivePlayer = authorizedPlayer ?: playPlayPlayer
    val libraryClient = remember(playPlayLibrary) { SpotifyLibraryClient(playPlayLibrary) }
    val connectTransport = remember(playPlayClient) { DesktopConnectTransport(playPlayClient) }
    val observer = remember(connectTransport) { ConnectObserver(connectTransport) }
    val trackRouter = remember(spotifySession, effectivePlayer, playPlayLibrary) {
        SpotifyTrackRouter(spotifySession::accountGeneration, spotifySession::playbackAccess, watchPlayback,
            effectivePlayer, localGeneration = { playPlayLibrary.generation })
    }
    val stateSaver = remember {
        Saver<SpotfurryState, String>(
            save = { it.saveSelection() },
            restore = { SpotfurryState.restoreSelection(it) }
        )
    }
    val appState = rememberSaveable(saver = stateSaver) { SpotfurryState.initial() }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    // A single Navigation3 root owns both pages. Old stacks used a separate HomeScreen entry.
    val backStack = androidx.compose.runtime.key("player-pager-v1") {
        rememberNavBackStack(NowPlayingScreen)
    }
    val pager = rememberPagerState(initialPage = PAGER_PAGE_PLAYER) { 3 }
    var returnToPlayer by remember { mutableStateOf(false) }
    val spotifyPlaybackClient = remember { SpotifyPlaybackClient() }
    val commands = remember(appState) { RemoteCommandQueue { watchPlayback.remoteEpoch } }
    val coroutineScope = rememberCoroutineScope()
    val currentScreen = backStack.lastOrNull()
    val interactive by androidx.compose.runtime.rememberUpdatedState(rememberInteractive())
    val live by watchPlayback.active.collectAsStateWithLifecycle()
    fun navigateTo(screen: SpotfurryScreen) {
        if (screen == NowPlayingScreen) returnToPlayer = true
        backStack.openOnce(screen)
    }

    // Do not put account-specific playlists, names or URLs in saved navigation state.
    val account by spotifySession.accountChanges.collectAsStateWithLifecycle()
    // Restore only the generic entry kind. Playlist names and identifiers stay in memory.
    var likedShelf by rememberSaveable { mutableStateOf(false) }
    var albumShelf by rememberSaveable { mutableStateOf(false) }
    var searchShelf by rememberSaveable { mutableStateOf<SearchSource?>(null) }
    var shelf by remember(spotifySession) { mutableStateOf<Pair<Long, SpotifyLibraryQuery>?>(null) }
    val localAccount by PlayPlayStateBus.flow.collectAsStateWithLifecycle()
    val localQueue = watchPlayback.queue
    val queueView by localQueue.view.collectAsStateWithLifecycle()
    val loadQueuePage = remember(spotifySession, libraryClient) {
        queueLoader(spotifySession, libraryClient)
    }
    LaunchedEffect(playPlayLibrary, localAccount.revision) { playPlayLibrary.discardStale() }
    LaunchedEffect(account, localAccount.revision) {
        libraryClient.diagnostics.resetIfChanged(libraryClient.accounts(spotifySession))
        val open = shelf
        if (open != null && (open.first != spotifySession.accountGeneration() ||
                !libraryClient.accounts(spotifySession).accepts(open.second))) {
            // Never retain another account's playlist title, or reopen that list on the new account.
            backStack.backFrom(SpotifyLibraryScreen)
            shelf = null
        }
        localQueue.accountChanged()
    }
    LaunchedEffect(account, localAccount.libraryRevision) { clearSpotifyCovers() }
    fun reconcileRemote() {
        appState.reconcileRemote(spotifySession.accountGeneration(), watchPlayback.remoteEpoch, playPlayLibrary.generation)
    }
    LaunchedEffect(account, localAccount.revision, live?.id) { reconcileRemote() }
    // A whole watch session can begin and end while the Activity is stopped.
    androidx.lifecycle.compose.LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { reconcileRemote() }
    fun openShelf(query: SpotifyLibraryQuery, search: SearchSource? = null) {
        val source = query.source
        if (backStack.lastOrNull() == SpotifyLibraryScreen || !libraryClient.accounts(spotifySession).accepts(query)) return
        searchShelf = search
        likedShelf = source == SpotifyLibrarySource.LikedSongs
        albumShelf = source == SpotifyLibrarySource.SavedAlbums || source is SpotifyLibraryAlbum
        shelf = spotifySession.accountGeneration() to libraryClient.bind(spotifySession, query)
        navigateTo(SpotifyLibraryScreen)
    }

    // Keep the catalog selection in memory only. Never identify a song by its title.
    fun watchQueue() = queueView?.takeIf { view ->
        val active = live
        active?.source == WatchSource.PLAYPLAY && active.id == view.session &&
            active.track.catalogTrackId == view.current.song.id && localQueue.owns(view.session)
    }
    fun watchSong() = watchQueue()?.current?.song

    fun inform(message: String) {
        Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
    }

    fun foreground() = interactive && lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
    fun showingRemote() = foreground() && remoteTransportVisible(backStack.lastOrNull(), pager.settledPage)

    suspend fun refreshSpotifyPlayback(generation: Int, visible: () -> Boolean = ::showingRemote) =
        appState.refreshRemotePlayback(generation, spotifySession, { watchPlayback.remoteEpoch },
            visible, spotifyPlaybackClient::currentPlayback, ::inform)

    fun ownerCurrent(owner: LibraryBinding) = when (owner.origin) {
        LibraryOrigin.LOCAL -> playPlayLibrary.generation == owner.generation
        LibraryOrigin.WEB -> spotifySession.accountGeneration() == owner.generation
    }

    fun dispatch(tap: Tap, preview: () -> Unit) {
        val ticket = watchPlayback.remoteEpoch ?: return
        if (!appState.isSpotifyPlayback) {
            preview()
            return
        }
        val owner = appState.remoteBinding ?: return
        if (!ownerCurrent(owner) || !appState.remoteSelected(owner, ticket) || !appState.remoteSnapshotFor(owner) ||
            !appState.controlAllowed || !showingRemote()) return
        val target = appState.remoteTarget ?: return
        if (tap.blockedBy(appState)) {
            inform("${tap.description()} · 当前设备或内容不支持")
            return
        }
        val generation = appState.spotifyGeneration
        val local = owner.origin == LibraryOrigin.LOCAL
        fun valid() = ticket == watchPlayback.remoteEpoch && appState.acceptsSpotifyResult(generation) &&
            ownerCurrent(owner) && showingRemote() && appState.controlAllowed && appState.remoteSelected(owner, ticket) &&
            appState.remoteSnapshotFor(owner) && (if (local) appState.remoteTarget === target else appState.remoteTarget?.id == target.id)
        coroutineScope.launch {
            if (!valid()) return@launch
            if (commands.isStartingTrack(generation)) {
                inform("正在点播，请稍后重试")
                return@launch
            }
            commands.submit(
                state = appState,
                tap = tap,
                send = { action ->
                    if (local) observer.command(owner, target, action, ::valid)
                    else spotifySession.authorized(CONTROL_PLAYBACK) { token ->
                        if (!valid() || spotifySession.playbackAccess() != Access.GRANTED)
                            return@authorized Result.failure(SpotifySessionException("CHANGED"))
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
                refresh = { if (!local) refreshSpotifyPlayback(generation) },
                failure = {
                    if (valid()) {
                        if (local) inform("${tap.description()} · ${it.spotifyHint()}")
                        else appState.applySpotifyPlaybackFailure(it, tap.description(), ::inform)
                    }
                }
            )
        }
    }

    fun canLeaveWatch(): Boolean {
        if (watchPlayback.active.value == null) return true
        inform("请先在播放器停止当前本机会话")
        return false
    }

    fun enterRemote(from: SpotfurryScreen) {
        if (!foreground() || backStack.lastOrNull() != from || !canLeaveWatch()) return
        if (from == NowPlayingScreen && (pager.settledPage != 0 || appState.queue.isNotEmpty())) return
        val epoch = watchPlayback.remoteEpoch ?: return
        // The Web account page is an explicit Web choice. The idle player prefers Desktop.
        val local = localAccount.libraryRevision
        if (from == NowPlayingScreen && local != playPlayLibrary.generation) return
        val owner = when {
            from == NowPlayingScreen && local != null -> LibraryBinding(LibraryOrigin.LOCAL, local)
            spotifySession.hasSession() -> LibraryBinding(LibraryOrigin.WEB, account)
            else -> {
                if (from != SpotifyAccountScreen) navigateTo(SpotifyAccountScreen)
                return
            }
        }
        if (!ownerCurrent(owner)) return
        appState.openSpotifyRemote(owner, epoch)
        navigateTo(NowPlayingScreen)
    }

    suspend fun playOnWatch(selection: SpotifySelection, stillSelected: () -> Boolean): WatchStartResult {
        if (!foreground() || !stillSelected() || selection.account != spotifySession.accountGeneration() ||
            backStack.lastOrNull() != SpotifyLibraryScreen) return WatchStartResult.Changed
        // Do not race two play requests. A slow status refresh or ordinary remote command,
        // however, must not keep an explicit watch choice waiting on the Web account.
        if (commands.isStartingTrack(appState.spotifyGeneration)) return WatchStartResult.Busy
        if (appState.isSpotifyPlayback) appState.returnToIdle()
        val revision = PlayPlayStateBus.flow.value.revision
        val generation = selection.account
        val ports = QueuePorts(trackRouter, generation, valid = {
            generation == spotifySession.accountGeneration() && revision == PlayPlayStateBus.flow.value.revision
        }, load = loadQueuePage, metadata = { song ->
            playPlayPlayer.rememberMetadata(song.id, song.name, song.artists.ifBlank { "Spotify" })
        })
        return localQueue.play(selection, ports) {
            interactive && stillSelected() && backStack.lastOrNull() == SpotifyLibraryScreen &&
                !commands.isBusy(appState.spotifyGeneration)
        }
    }

    suspend fun playFromLibrary(
        selection: SpotifySelection, target: RemoteDevice, chooser: ConnectObserver?, stillSelected: () -> Boolean
    ): Boolean {
        if (!canLeaveWatch()) return false
        val ticket = watchPlayback.remoteEpoch ?: return false
        val owner = selection.binding
        val local = owner.origin == LibraryOrigin.LOCAL
        if (local != (chooser != null)) return false
        var accepted = false
        fun current() = foreground() && watchPlayback.remoteEpoch == ticket && stillSelected() && ownerCurrent(owner) &&
            selection.account == spotifySession.accountGeneration() && backStack.lastOrNull() == SpotifyLibraryScreen &&
            (local || spotifySession.playbackAccess() == Access.GRANTED)
        commands.startTrack(
            state = appState,
            isCurrent = ::current,
            busy = { inform("上一操作尚未完成，请稍后重试") },
            send = {
                trackRouter.requestRemote(selection, target, ::current, checkDevice = {
                    if (chooser != null) Result.success(chooser.device(owner))
                    else spotifySession.authorized(READ_PLAYBACK) { token ->
                        if (current()) spotifyPlaybackClient.checkDevice(token)
                        else Result.failure(SpotifySessionException("CHANGED"))
                    }
                }) { uri, confirmed, valid ->
                    if (chooser != null) chooser.play(owner, confirmed, uri, valid)
                    else spotifySession.authorized(CONTROL_PLAYBACK) { token ->
                        if (!valid()) Result.failure(SpotifySessionException("CHANGED"))
                        else spotifyPlaybackClient.playTrack(token, uri, confirmed)
                    }
                }
            },
            complete = { result ->
                result.onFailure { inform("点播 · ${it.spotifyHint()}") }.onSuccess {
                    appState.openSpotifyRemote(owner, ticket)
                    accepted = true
                }
            }
        )
        if (accepted && !local) {
            // Stay on the collection. Acknowledging a command is not a playback snapshot.
            val started = appState.spotifyGeneration
            coroutineScope.launch {
                refreshSpotifyPlayback(started) { foreground() && backStack.lastOrNull() == SpotifyLibraryScreen }
            }
        }
        return accepted
    }

    fun togglePlayPause() = dispatch(Tap.PlayPause, appState::togglePlayPause)
    fun skipNext() = dispatch(Tap.Next, appState::skipNext)
    fun skipPrevious() = dispatch(Tap.Previous, appState::skipPrevious)
    fun changeVolume(delta: Int) = dispatch(Tap.Volume(delta)) { appState.changeVolume(delta) }
    fun toggleShuffle() = dispatch(Tap.Shuffle, appState::toggleShuffle)
    fun cycleRepeat() = dispatch(Tap.Repeat, appState::cycleRepeat)
    fun handleSleepTimerExpire() {
        val activeWatch = watchPlayback.active.value
        if (activeWatch != null) {
            watchPlayback.pause(activeWatch.id)
        } else if (appState.isPlaying) {
            togglePlayPause()
        }
    }
    var lastRemoteTrackId by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(live == null, appState.currentTrack.id) {
        val currentId = appState.currentTrack.id.takeIf { live == null && !appState.isSpotifyNotice && appState.queue.isNotEmpty() }
        val prev = lastRemoteTrackId
        lastRemoteTrackId = currentId
        if (prev != null && currentId != null && prev != currentId &&
            watchSleepTimer.state.value == SleepTimerState.EndOfTrack &&
            watchSleepTimer.consumeEndOfTrack() && appState.isPlaying
        ) {
            togglePlayPause()
        }
    }
    val launchDest by LaunchNavigationBus.destination.collectAsStateWithLifecycle()
    LaunchedEffect(launchDest) {
        val dest = launchDest ?: return@LaunchedEffect
        if (!LaunchNavigationBus.consume(dest)) return@LaunchedEffect
        while (backStack.size > 1) backStack.removeLastOrNull()
        when (dest) {
            LaunchNavigationBus.DEST_PLAYER -> pager.scrollToPage(PAGER_PAGE_PLAYER)
            LaunchNavigationBus.DEST_HOME -> pager.scrollToPage(PAGER_PAGE_HOME)
            LaunchNavigationBus.DEST_LIKED -> {
                pager.scrollToPage(PAGER_PAGE_HOME)
                openShelf(SpotifyLibraryQuery(SpotifyLibrarySource.LikedSongs))
            }
        }
    }

    val showTransport = remoteTransportVisible(currentScreen, pager.settledPage)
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
    // A queue can continue a Desktop session (including across screen-off), never start one
    // just because an empty queue destination was opened or restored.
    val desktopQueue = remember(currentScreen, localAccount.libraryRevision, watchPlayback.remoteEpoch) {
        appState.desktopOwner(localAccount.libraryRevision, watchPlayback.remoteEpoch, currentScreen == QueueScreen) != null
    }
    val desktopRemote = rememberDesktopRemote(appState, observer, localAccount.libraryRevision,
        live == null && interactive && showTransport && (currentScreen == NowPlayingScreen || desktopQueue)) {
        showingRemote() && (backStack.lastOrNull() == NowPlayingScreen || desktopQueue || appState.isSpotifyPlayback)
    }
    val pollSpotify = appState.shouldPollSpotify && plan.pollRemote &&
        appState.remoteSelected(account, watchPlayback.remoteEpoch)
    LaunchedEffect(lifecycle, generation, pollSpotify, account) {
        if (!pollSpotify) return@LaunchedEffect
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            while (appState.acceptsSpotifyResult(generation) &&
                appState.remoteSelected(spotifySession.accountGeneration(), watchPlayback.remoteEpoch)) {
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
                    fun browse() {
                        coroutineScope.launch { pager.animateScrollToPage(PAGER_PAGE_HOME) }
                    }
                    fun showPlayer() {
                        coroutineScope.launch { pager.animateScrollToPage(PAGER_PAGE_PLAYER) }
                    }
                    val sharedPlayer: @Composable (Boolean) -> Unit = { active ->
                        val session = live
                        if (session != null) {
                            val song = watchSong()
                            val queue = watchQueue()
                            val localRevision = localAccount.libraryRevision
                            // Local playback edits only the matching local desktop-credential library,
                            // never a separate Web API account.
                            val saves = if (session.source == WatchSource.PLAYPLAY && localRevision != null) {
                                song?.webUrl?.let { rememberLocalSaveActions(playPlayLibrary, it, active, localRevision) }
                            } else {
                                null
                            }
                            LocalAudioRoute(
                                onBack = { navigateTo(LibraryScreen) },
                                interactive = active,
                                fromHome = true,
                                onBrowse = ::browse,
                                onOpenQueue = { navigateTo(QueueScreen) },
                                coverUrl = song?.coverUrl,
                                trackUrl = song?.webUrl,
                                watchQueue = queue,
                                onPreviousLocal = { if (active) queue?.let { localQueue.previous(it.session) } },
                                onNextLocal = { if (active) queue?.let { localQueue.next(it.session) } },
                                saves = saves
                            )
                        } else {
                            val owner = appState.remoteBinding?.takeIf(::ownerCurrent)
                            val desktop = owner?.origin == LibraryOrigin.LOCAL
                            val view = desktopRemote.view?.takeIf { desktop && it.owner == owner }
                            val url = appState.currentTrack.webUrl
                            val saves = when {
                                owner == null || url == null || !appState.remoteSnapshotFor(owner) -> null
                                desktop -> rememberLocalSaveActions(playPlayLibrary, url, active, owner.generation)
                                spotifySession.hasSession() -> rememberSaveActions(
                                    spotifySession, spotifyPlaybackClient, url, active, owner.generation)
                                else -> null
                            }
                            val selection = appState.spotifyGeneration
                            androidx.compose.runtime.key(selection, appState.remoteControlKey) {
                                NowPlayingRoute(
                                    state = appState,
                                    onTogglePlayPause = ::togglePlayPause,
                                    onSkipNext = ::skipNext,
                                    onSkipPrevious = ::skipPrevious,
                                    onExit = { if (active && showingRemote()) desktopRemote.exit(selection) },
                                    onOpenRemote = { if (active) enterRemote(NowPlayingScreen) },
                                    onVolumeChange = ::changeVolume,
                                    onOpenQueue = { navigateTo(QueueScreen) },
                                    onBrowse = ::browse,
                                    onOpenLibrary = { navigateTo(LibraryScreen) },
                                    active = active,
                                    connectDevices = if (desktop) view?.cluster?.devices.orEmpty() else null,
                                    connectStatus = view?.status,
                                    saves = saves
                                )
                            }
                        }
                    }
                    entryProvider<NavKey> {
                        entry<NowPlayingScreen> {
                            val rootActive = backStack.lastOrNull() == NowPlayingScreen
                            LaunchedEffect(rootActive, returnToPlayer) {
                                if (rootActive && returnToPlayer) {
                                    pager.scrollToPage(PAGER_PAGE_PLAYER)
                                    returnToPlayer = false
                                }
                            }
                            BackHandler(enabled = rootActive && pager.currentPage != PAGER_PAGE_PLAYER, onBack = ::showPlayer)
                            // ScalingLazyColumn consumes movement first. Only unconsumed downward
                            // scroll at the very top reaches the enclosing vertical pager.
                            VerticalPagerScreen(state = pager, key = { it }) { page ->
                                val visible = rootActive && interactive && pager.settledPage == page
                                when (page) {
                                    PAGER_PAGE_COVER -> {
                                        val session = live
                                        val localRotary = rememberLocalRotaryVolume(visible && (session != null || !appState.isSpotifyPlayback))
                                        if (session != null) {
                                            val song = watchSong()
                                            val queue = watchQueue()
                                            FullCoverScreen(
                                                title = session.track.title,
                                                coverUrl = song?.coverUrl,
                                                playing = session.track.phase == WatchPhase.PLAYING,
                                                canSkipNext = queue?.canNext == true && !queue.busy,
                                                active = visible,
                                                rotaryVolumeFraction = localRotary.fraction,
                                                onRotaryVolumeStep = localRotary.step,
                                                onTogglePlayPause = {
                                                    if (session.track.phase == WatchPhase.PLAYING) {
                                                        watchPlayback.pause(session.id)
                                                    } else if (session.track.phase == WatchPhase.PAUSED) {
                                                        watchPlayback.resume(session.id)
                                                    }
                                                },
                                                onSkipNext = {
                                                    if (visible) queue?.let { localQueue.next(it.session) }
                                                }
                                            )
                                        } else {
                                            val hasTrack = !appState.isSpotifyNotice && appState.queue.isNotEmpty()
                                            val remote = appState.isSpotifyPlayback
                                            val remoteVol = appState.volumePercent?.takeIf { remote && appState.controlAllowed }
                                            FullCoverScreen(
                                                title = if (hasTrack) appState.currentTrack.title else null,
                                                coverUrl = if (hasTrack && remote && appState.currentTrack.webUrl != null) {
                                                    appState.currentTrack.coverUrl
                                                } else null,
                                                playing = hasTrack && appState.isPlaying,
                                                canSkipNext = hasTrack && !Tap.Next.blockedBy(appState),
                                                active = visible,
                                                rotaryVolumeFraction = if (remote) remoteVol?.let { it / 100f } else localRotary.fraction,
                                                onRotaryVolumeStep = when {
                                                    remote && remoteVol != null -> { dir -> changeVolume(dir * 5) }
                                                    !remote -> localRotary.step
                                                    else -> null
                                                },
                                                onTogglePlayPause = {
                                                    if (hasTrack) togglePlayPause() else browse()
                                                },
                                                onSkipNext = {
                                                    if (visible && hasTrack) skipNext()
                                                }
                                            )
                                        }
                                    }
                                    PAGER_PAGE_PLAYER -> sharedPlayer(visible)
                                    PAGER_PAGE_HOME -> HomeRoute(
                                        session = spotifySession, client = libraryClient,
                                        onLibrary = { navigateTo(LibraryScreen) },
                                        onSettings = { navigateTo(SettingsScreen) },
                                        onPlayer = ::showPlayer,
                                        onSearch = { openShelf(SpotifyLibraryQuery(), search = it) },
                                        onOpen = { openShelf(it) },
                                        playingSourceKey = watchQueue()?.sourceKey,
                                        visible = visible
                                    )
                                }
                            }
                        }
                        entry<LibraryScreen> {
                            LibraryRoute(
                                onOpen = { openShelf(it) }
                            )
                        }
                        entry<SettingsScreen> {
                            SettingsRoute(
                                session = spotifySession,
                                playPlayLibrary = playPlayLibrary,
                                onOpenSpotifyAccount = { navigateTo(SpotifyAccountScreen) },
                                onOpenPlayPlaySettings = { navigateTo(PlayPlaySettingsScreen) },
                                onOpenAudioQuality = { navigateTo(AudioQualityScreen) },
                                onOpenLabTools = { navigateTo(LabToolsScreen) }
                            )
                        }
                        entry<AudioQualityScreen> {
                            AudioQualityRoute()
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
                                session = spotifySession,
                                library = libraryClient,
                                onOpenLocalFile = { navigateTo(LocalDocumentScreen) },
                                onOpenOnlineAudio = { navigateTo(OnlineAudioScreen) },
                                onOpenLocalAudio = { navigateTo(if (live == null) LocalAudioScreen else NowPlayingScreen) },
                                onOpenAppleMusic = { navigateTo(AppleMusicScreen) },
                                onOpenWidevine = { navigateTo(SpotifyWidevineScreen) },
                                onQueueLoaded = { playlist ->
                                    if (canLeaveWatch()) {
                                        appState.loadPlaylist(playlist)
                                        navigateTo(NowPlayingScreen)
                                    }
                                }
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
                            val active = live
                            val visible = active == null && interactive && backStack.lastOrNull() == QueueScreen
                            val owner = appState.remoteBinding
                            val upcoming = if (owner?.origin == LibraryOrigin.LOCAL) {
                                val cluster = desktopRemote.view?.takeIf { it.owner == owner }?.cluster
                                rememberConnectQueue(playPlayLibrary, owner.generation, cluster?.upcoming.orEmpty(),
                                    visible && cluster != null && ownerCurrent(owner) && appState.remoteSnapshotFor(owner))
                            } else rememberUpcoming(spotifySession, spotifyPlaybackClient, appState, visible)
                            val queue = watchQueue()
                            fun control(local: (Long) -> Unit, other: () -> Unit) {
                                if (interactive && backStack.lastOrNull() == QueueScreen) {
                                    if (queue != null) local(queue.session)
                                    else if (active == null && watchPlayback.active.value == null) other()
                                }
                            }
                            QueueRoute(
                                state = appState,
                                watchQueue = queue,
                                onSelectLocal = { slot -> control({ localQueue.select(it, slot) }, {}) },
                                onSkipNext = { control(localQueue::next, ::skipNext) },
                                onToggleShuffle = { control(localQueue::toggleShuffle, ::toggleShuffle) },
                                onCycleRepeat = { control(localQueue::cycleRepeat, ::cycleRepeat) },
                                onSleepTimerExpire = ::handleSleepTimerExpire,
                                upcoming = upcoming.rows, queueMessage = upcoming.message,
                                localTitle = active?.track?.title, localArtist = active?.track?.artist,
                                localCover = watchSong()?.coverUrl,
                                onSelectTrack = { track ->
                                    if (watchPlayback.active.value == null && !appState.isSpotifyPlayback) {
                                        appState.selectQueueItem(track)
                                    }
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
                                searchMode = searchShelf,
                                playingSlot = watchQueue()?.let { it.sourceKey to it.current.slot },
                                resolveCollection = { page, shuffle, current ->
                                    val web = spotifySession.accountGeneration()
                                    val revision = PlayPlayStateBus.flow.value.revision
                                    collectionSeed(page, shuffle, loadQueuePage, valid = {
                                        current() && web == spotifySession.accountGeneration() &&
                                            revision == PlayPlayStateBus.flow.value.revision
                                    })
                                },
                                initial = shelf?.takeIf { it.first == account }?.second
                                    ?: SpotifyLibraryQuery(when {
                                        albumShelf -> SpotifyLibrarySource.SavedAlbums
                                        likedShelf -> SpotifyLibrarySource.LikedSongs
                                        else -> SpotifyLibrarySource.Playlists
                                    }),
                                playingUrl = if (live == null) {
                                    val owner = appState.remoteBinding
                                    appState.currentTrack.webUrl.takeIf {
                                        owner != null && ownerCurrent(owner) && appState.remoteSnapshotFor(owner) &&
                                            owner == libraryClient.accounts(spotifySession).binding(
                                                com.weifurry.spotfurry.data.spotify.LibraryRead.TRACK_SEARCH) && appState.isPlaying
                                    }
                                } else watchSong()?.webUrl.takeIf { live?.track?.phase == WatchPhase.PLAYING },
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
                                connectTransport = connectTransport,
                                interactive = interactive && backStack.lastOrNull() == SpotifyLibraryScreen,
                                router = trackRouter,
                                onPlayOnWatch = ::playOnWatch,
                                onPlayRemote = ::playFromLibrary
                            )
                        }
                        entry<SpotifyAccountScreen> {
                            SpotifyAccountRoute(
                                account = spotifySession,
                                onUseRemote = { enterRemote(SpotifyAccountScreen) },
                                onDisconnect = {
                                    if (backStack.lastOrNull() == SpotifyAccountScreen) {
                                        try {
                                            // This page owns the Web account only. Local sign-out lives in local settings.
                                            spotifySession.clear()
                                            clearSpotifyCovers()
                                            reconcileRemote()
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

private fun RepeatMode.asSpotifyMode(): SpotifyRepeatMode =
    when (this) {
        RepeatMode.Off -> SpotifyRepeatMode.Off
        RepeatMode.Queue -> SpotifyRepeatMode.Context
        RepeatMode.Track -> SpotifyRepeatMode.Track
    }

private const val SPOTIFY_ACTIVE_POLL_INTERVAL_MS = 5_000L
private const val SPOTIFY_IDLE_POLL_INTERVAL_MS = 10_000L

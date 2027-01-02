@file:OptIn(com.google.android.horologist.annotations.ExperimentalHorologistApi::class)

package com.weifurry.spotfurry.presentation.routes

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.filled.QueueMusic
import androidx.compose.material.icons.filled.*
import androidx.compose.material.icons.outlined.Watch
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.wear.compose.material.ChipDefaults
import androidx.wear.compose.material3.IconButtonDefaults
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.material3.ScreenScaffold
import androidx.wear.compose.material3.Text
import com.google.android.horologist.compose.layout.ScalingLazyColumn
import com.google.android.horologist.compose.layout.ScalingLazyColumnState
import com.google.android.horologist.compose.layout.rememberResponsiveColumnState
import com.google.android.horologist.compose.material.Chip
import com.google.android.horologist.compose.material.Icon
import com.google.android.horologist.compose.material.ResponsiveListHeader
import com.google.android.horologist.images.base.paintable.BitmapPaintable.Companion.asPaintable
import com.google.android.horologist.images.base.paintable.ImageVectorPaintable.Companion.asPaintable
import com.google.android.horologist.media.ui.material3.components.MediaArtwork
import com.google.android.horologist.media.ui.material3.components.background.ArtworkImageBackground
import com.google.android.horologist.media.ui.material3.components.controls.MediaButton
import com.google.android.horologist.media.ui.material3.components.controls.PlayButton
import com.google.android.horologist.media.ui.material3.components.display.MessageMediaDisplay
import com.google.android.horologist.media.ui.material3.components.display.TextMediaDisplay
import com.google.android.horologist.media.ui.material3.screens.entity.DefaultEntityScreenHeader
import com.weifurry.spotfurry.connect.ConnectObserver
import com.weifurry.spotfurry.connect.ConnectTransport
import com.weifurry.spotfurry.data.spotify.LibraryAccounts
import com.weifurry.spotfurry.data.spotify.LibraryBinding
import com.weifurry.spotfurry.data.spotify.LibraryOrigin
import com.weifurry.spotfurry.data.spotify.LibraryRead
import com.weifurry.spotfurry.data.spotify.SpotifyLibraryAlbum
import com.weifurry.spotfurry.data.spotify.SpotifyLibrarySource.SavedAlbums
import com.weifurry.spotfurry.data.spotify.spotifyAlbumHint
import com.weifurry.spotfurry.data.spotify.SpotifyLibraryClient
import com.weifurry.spotfurry.data.spotify.SpotifyLibraryPage
import com.weifurry.spotfurry.data.spotify.SpotifyLibraryPlaylist
import com.weifurry.spotfurry.data.spotify.SpotifyLibraryQuery
import com.weifurry.spotfurry.data.spotify.SpotifyLibrarySong
import com.weifurry.spotfurry.data.spotify.SpotifyLibrarySource
import com.weifurry.spotfurry.data.spotify.SpotifyLibrarySource.LikedSongs
import com.weifurry.spotfurry.data.spotify.SpotifyLibrarySource.Playlists
import com.weifurry.spotfurry.data.spotify.SpotifyPlaybackClient
import com.weifurry.spotfurry.data.spotify.SpotifySession
import com.weifurry.spotfurry.data.spotify.SpotifySessionException
import com.weifurry.spotfurry.data.spotify.READ_PLAYBACK
import com.weifurry.spotfurry.data.spotify.connectDeviceHint
import com.weifurry.spotfurry.data.spotify.read
import com.weifurry.spotfurry.data.spotify.spotifyLibraryHint
import com.weifurry.spotfurry.diagnostics.WatchDrmProbe
import com.weifurry.spotfurry.diagnostics.WatchDrmReport
import com.weifurry.spotfurry.playplay.libraryRevision
import com.weifurry.spotfurry.playback.Access
import com.weifurry.spotfurry.playback.ActivePlayback
import com.weifurry.spotfurry.playback.DeviceCheck
import com.weifurry.spotfurry.playback.QueueFeed
import com.weifurry.spotfurry.playback.Readiness
import com.weifurry.spotfurry.playback.RemoteDevice
import com.weifurry.spotfurry.playback.SpotifySelection
import com.weifurry.spotfurry.playback.SpotifyTrackRouter
import com.weifurry.spotfurry.playback.SpotifyWatchAccess
import com.weifurry.spotfurry.playback.WatchPhase
import com.weifurry.spotfurry.playback.WatchQueuePage
import com.weifurry.spotfurry.playback.WatchQueueSeed
import com.weifurry.spotfurry.playback.WatchStartResult
import com.weifurry.spotfurry.playback.WatchSource
import com.weifurry.spotfurry.playback.playbackAccess
import com.weifurry.spotfurry.playback.readiness
import com.weifurry.spotfurry.playback.watchPlayback
import com.weifurry.spotfurry.presentation.components.AlbumAccess
import com.weifurry.spotfurry.presentation.components.SpotifyAttribution
import com.weifurry.spotfurry.presentation.components.SwipeToQueueRow
import com.weifurry.spotfurry.presentation.components.TrackSubtitleRow
import com.weifurry.spotfurry.presentation.components.artworkAccent
import com.weifurry.spotfurry.presentation.components.rememberSpotifyArtwork
import com.weifurry.spotfurry.presentation.theme.SpotfurryColors
import com.weifurry.spotfurry.widevine.SpotifyTrackCheck
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

// At most one window per level, held in composition only. Returning from a song
// or a playlist restores the scroll position without fetching the parent again.
private class LibraryWindow(val query: SpotifyLibraryQuery) {
    var page by mutableStateOf<SpotifyLibraryPage?>(null)
    var error by mutableStateOf<String?>(null)
    var returnedRequest by mutableStateOf<SongSelection?>(null)
}

// One explicit tap owns either a Web result or a live observer, never both.
internal class ConnectLookup(val epoch: Long = 0L, val observer: ConnectObserver? = null) {
    var check by mutableStateOf<DeviceCheck>(DeviceCheck.Checking)
        private set

    fun targets(device: RemoteDevice) = (check as? DeviceCheck.Active)?.device === device

    suspend fun load(current: () -> Boolean, query: suspend () -> Result<DeviceCheck>) {
        if (observer != null || check != DeviceCheck.Checking || !current()) return
        val result = query()
        currentCoroutineContext().ensureActive()
        if (current()) check = result.getOrElse { DeviceCheck.Failed(it.connectDeviceHint()) }
    }

    suspend fun observe(owner: LibraryBinding, current: () -> Boolean) {
        val context = currentCoroutineContext()
        fun valid() = context.isActive && current()
        if (!valid()) return
        checkNotNull(observer).observe(owner, ::valid) { view ->
            if (valid()) check = view.check
        }
    }
}

// One explicit header tap per request. Returning to an identical list is not consent
// to reopen the chooser for a previous tap, even if its resolver ignores cancellation.
internal class CollectionPicker {
    class Request(val shuffle: Boolean)
    class Failure(val shuffle: Boolean, val message: String)

    var pending by mutableStateOf<Request?>(null)
        private set
    var failure by mutableStateOf<Failure?>(null)
        private set

    fun start(shuffle: Boolean) {
        if (pending != null) return
        failure = null
        pending = Request(shuffle)
    }

    fun cancel() {
        pending = null
        failure = null
    }

    suspend fun load(
        request: Request,
        page: WatchQueuePage,
        current: () -> Boolean,
        resolve: suspend (WatchQueuePage, Boolean, () -> Boolean) -> WatchQueueSeed?
    ): WatchQueueSeed? {
        val context = currentCoroutineContext()
        fun valid() = context.isActive && pending === request && current()
        try {
            if (!valid()) return null
            val seed = resolve(page, request.shuffle, ::valid)
            context.ensureActive()
            if (!valid()) return null
            if (seed == null) failure = Failure(request.shuffle, "未找到可播放的歌曲")
            return seed
        } catch (e: Exception) {
            context.ensureActive()
            if (e is CancellationException && e !is TimeoutCancellationException) throw e
            if (valid()) failure = Failure(request.shuffle, "读取歌曲列表失败")
            return null
        } finally {
            if (pending === request) pending = null
        }
    }
}

// Each opening gets a new identity, even when the user reselects the same row.
internal class SongSelection(seed: WatchQueueSeed, account: Long) {
    val song = seed.song
    val request = SpotifySelection(song, account, seed)
    // Search can have a different owner from its containing library window. Null is not Web.
    private val read = when (val feed = seed.page.feed) {
        is QueueFeed.Library -> feed.source.read
        is QueueFeed.Search -> if (feed.liked) LibraryRead.LIKES else LibraryRead.TRACK_SEARCH
        is QueueFeed.Single -> null
    }
    private val remoteRequest = seed.page.feed.binding?.let { SpotifySelection(song, account, binding = it) }

    fun remoteFor(accounts: LibraryAccounts): SpotifySelection? = remoteRequest?.takeIf {
        it.account == accounts.web && read != null && it.binding == accounts.binding(read)
    }

    val order = if (seed.shuffle) "随机播放" else "顺序播放"
    var sending by mutableStateOf(false)
    var startingWatch by mutableStateOf(false)
    var watchResult by mutableStateOf<WatchStartResult?>(null)
    var watchSessionId: Long? = null
    val pending get() = sending || startingWatch
    var showWidevine by mutableStateOf(false)
    var drmReport by mutableStateOf<WatchDrmReport?>(null)
    // A song choice is not a request to look up Spotify Connect devices.
    var remote by mutableStateOf<ConnectLookup?>(null)

    // Keep observing while sending; a new local session, even one that already ended, revokes the tap.
    fun ownsLookup(lookup: ConnectLookup, epoch: Long?) =
        !startingWatch && remote === lookup && lookup.epoch == epoch
}

/** After resume, only the same session can complete this choice. null means still waiting. */
internal fun watchChoiceStatus(
    result: WatchStartResult, sessionId: Long?, songId: String, active: ActivePlayback?
): WatchStartResult? {
    if (result != WatchStartResult.Playing && result != WatchStartResult.Paused) return result
    if (active == null || active.id != sessionId || active.source != WatchSource.PLAYPLAY ||
        active.track.catalogTrackId != songId) return WatchStartResult.Stopped
    return when (active.track.phase) {
        WatchPhase.PLAYING -> WatchStartResult.Playing
        WatchPhase.PAUSED -> WatchStartResult.Paused
        WatchPhase.WAITING -> null
    }
}

internal enum class LibraryBackTarget { SONG_LIST, PLAYLISTS, ALBUMS, PARENT }

internal fun SpotifyLibrarySource.isLibraryIndex() = this == Playlists || this == SavedAlbums

internal fun libraryBackTarget(
    initialSource: SpotifyLibrarySource,
    source: SpotifyLibrarySource,
    songOpen: Boolean
): LibraryBackTarget = when {
    songOpen -> LibraryBackTarget.SONG_LIST
    initialSource == SavedAlbums && source is SpotifyLibraryAlbum -> LibraryBackTarget.ALBUMS
    initialSource == Playlists && source != Playlists -> LibraryBackTarget.PLAYLISTS
    else -> LibraryBackTarget.PARENT
}

internal fun SpotifyLibrarySong.matchesPlayback(playingUrl: String?): Boolean =
    !playingUrl.isNullOrBlank() && webUrl == playingUrl

// In the originating queue, a URL alone cannot distinguish repeated entries.
internal fun WatchQueuePage.matchesPlayback(
    song: SpotifyLibrarySong, index: Int, playingUrl: String?, playingSlot: Pair<String, Int>?
): Boolean = song.matchesPlayback(playingUrl) &&
    (playingSlot == null || playingSlot.first != sourceKey || matches(playingSlot.first, playingSlot.second, index))

@Composable
internal fun SpotifyLibraryRoute(
    initial: SpotifyLibraryQuery,
    searchMode: SearchSource?,
    playingUrl: String?,
    playingSlot: Pair<String, Int>? = null,
    resolveCollection: suspend (WatchQueuePage, Boolean, () -> Boolean) -> WatchQueueSeed?,
    session: SpotifySession,
    client: SpotifyLibraryClient,
    onBack: () -> Unit,
    onAccount: () -> Unit,
    onPlayPlaySettings: () -> Unit = onAccount,
    playbackClient: SpotifyPlaybackClient,
    connectTransport: ConnectTransport,
    interactive: Boolean,
    router: SpotifyTrackRouter,
    onPlayOnWatch: suspend (SpotifySelection, () -> Boolean) -> WatchStartResult,
    onPlayRemote: suspend (SpotifySelection, RemoteDevice, ConnectObserver?, () -> Boolean) -> Boolean
) {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    // Capture this composition's value; old callbacks must not follow a replacement account.
    val account = session.accountChanges.collectAsStateWithLifecycle().value
    val playPlayState by com.weifurry.spotfurry.playplay.PlayPlayStateBus.flow.collectAsStateWithLifecycle()
    val playPlayLibraryKey = playPlayState.libraryRevision
    // Do not even draw a stale collection header during the account-change transition.
    if (!client.accounts(session).accepts(initial)) {
        MessageMediaDisplay(message = "音乐库来源已变化，请重新打开")
        return
    }
    val initialSource = initial.source
    val rootSource = if (initialSource == SavedAlbums || initialSource is SpotifyLibraryAlbum) SavedAlbums else Playlists
    val browsingKey = playPlayLibraryKey
    fun newRoot() = LibraryWindow(client.bind(session,
        if (initialSource == rootSource) initial else SpotifyLibraryQuery(rootSource)))
    var root by remember(session, client, account, browsingKey, initial) {
        mutableStateOf(newRoot())
    }
    var detail by remember(session, client, account, browsingKey, initial) {
        mutableStateOf(initial.takeUnless { initialSource.isLibraryIndex() }?.let { LibraryWindow(client.bind(session, it)) })
    }
    var selected by remember(session, client, account, playPlayLibraryKey, initial) {
        mutableStateOf<SongSelection?>(null)
    }
    var leaving by remember(session, client) { mutableStateOf(false) }
    val window = detail ?: root
    // The existing library destination owns search and the same song/device chooser.
    // Only the generic screen kind survives recreation; never persist queries or results.
    val search = searchMode?.let { mode ->
        remember(root, mode) {
            val owner = client.accounts(session)
            MusicSearchState(mode) { target ->
                owner.binding(when (target) {
                    SearchSource.LIKED -> LibraryRead.LIKES
                    SearchSource.CATALOG -> LibraryRead.TRACK_SEARCH
                    SearchSource.ALBUM -> LibraryRead.ALBUM_SEARCH
                })
            }
        }
    }
    val searchRoot = search != null && window === root
    val selection = selected
    val song = selection?.song
    val source = window.query.source
    val backTarget = libraryBackTarget(initialSource, source, selection != null)
    val latestWindow by rememberUpdatedState(window)
    val latestInteractive by rememberUpdatedState(interactive)

    fun current() = !leaving && account == session.accountGeneration() &&
        playPlayLibraryKey == com.weifurry.spotfurry.playplay.PlayPlayStateBus.flow.value.libraryRevision &&
        window === latestWindow && window === (detail ?: root) && selection === selected &&
        lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)

    fun stillCurrent() = latestInteractive && current()

    // Keep the local request alive if the user backs up to the list while the service prepares.
    // The captured selection and window still have to match before dispatch and dismissal.
    val watchScope = rememberCoroutineScope()
    fun finishChoice(accepted: Boolean) {
        if (accepted && stillCurrent()) selected = null
    }

    fun show(query: SpotifyLibraryQuery) {
        if (!current()) return
        val next = LibraryWindow(client.bind(session, query))
        if (query.source == rootSource) root = next else detail = next
    }

    fun leave(action: () -> Unit) {
        if (!current()) return
        // The same session object can be signed into another account while away.
        leaving = true
        selection?.remote = null
        selected = null
        detail = null
        root = newRoot()
        action()
    }

    fun back() {
        if (!current()) return
        when (backTarget) {
            LibraryBackTarget.SONG_LIST -> {
                selection?.remote = null
                window.returnedRequest = selection?.takeIf { it.startingWatch }
                selected = null
            }
            LibraryBackTarget.PLAYLISTS, LibraryBackTarget.ALBUMS -> detail = null
            LibraryBackTarget.PARENT -> leave(onBack)
        }
    }

    // A collection opened from a preview has no intermediate index to pop.
    BackHandler(enabled = backTarget != LibraryBackTarget.PARENT, onBack = ::back)
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { leaving = false }
    val firstAlbums = if (source == SavedAlbums && window.query.offset == 0 && !leaving) {
        rememberAlbumPreview(session, client, interactive).model
    } else null
    LaunchedEffect(lifecycle, window, leaving, searchRoot, firstAlbums) {
        if (leaving || searchRoot || firstAlbums != null || window.page != null || window.error != null) return@LaunchedEffect
        lifecycle.currentStateFlow.first { it.isAtLeast(Lifecycle.State.RESUMED) }
        val result = client.load(session, window.query)
        currentCoroutineContext().ensureActive()
        if (leaving || window !== (detail ?: root) || account != session.accountGeneration()) return@LaunchedEffect
        result.onSuccess { window.page = it }.onFailure {
            window.error = if (window.query.albumQuery) it.spotifyAlbumHint() else it.spotifyLibraryHint()
        }
    }

    if (leaving) return
    val lifecycleState by lifecycle.currentStateFlow.collectAsState()
    val live by watchPlayback.active.collectAsStateWithLifecycle()
    val visible = interactive && lifecycleState.isAtLeast(Lifecycle.State.RESUMED)
    LifecycleEventEffect(Lifecycle.Event.ON_PAUSE) { selection?.remote = null }
    val lookup = selection?.remote
    val remoteRequest = selection?.remoteFor(client.accounts(session))
    fun sameRequest() = selection != null && remoteRequest != null && stillCurrent() &&
        selection.remoteFor(client.accounts(session)) === remoteRequest
    fun lookupCurrent() = lookup != null && selection.ownsLookup(lookup, watchPlayback.remoteEpoch) && sameRequest()

    val observing = visible && live == null && lookupCurrent()
    val access = remember(session, remoteRequest, lookup, visible) {
        when (remoteRequest?.binding?.origin) {
            LibraryOrigin.LOCAL -> Access.GRANTED // Admit the check only. The observer determines control eligibility.
            LibraryOrigin.WEB -> session.playbackAccess()
            null -> Access.SIGN_IN
        }
    }
    val check = if (observing) lookup?.check else null
    val status = readiness(access, live != null, remoteRequest?.song?.remoteUri != null, check)
    // Neither a push (including a restriction change) nor sending the command ends observation.
    LaunchedEffect(selection, lookup, observing) {
        if (selection == null || lookup == null) return@LaunchedEffect
        if (!observing || remoteRequest == null || !lookupCurrent()) {
            if (selection.remote === lookup) selection.remote = null
            return@LaunchedEffect
        }
        if (access != Access.GRANTED) return@LaunchedEffect
        when (remoteRequest.binding.origin) {
            LibraryOrigin.LOCAL -> lookup.observe(remoteRequest.binding, ::lookupCurrent)
            LibraryOrigin.WEB -> lookup.load(::lookupCurrent) {
                session.authorized(READ_PLAYBACK) { token ->
                    if (lookupCurrent()) playbackClient.checkDevice(token)
                    else Result.failure(SpotifySessionException("CHANGED"))
                }
            }
        }
        currentCoroutineContext().ensureActive()
        if (selection.remote === lookup && !lookupCurrent()) selection.remote = null
    }
    LaunchedEffect(selection, selection?.showWidevine, visible, live?.id, access, account) {
        if (selection == null) return@LaunchedEffect
        selection.drmReport = null
        if (!visible || !selection.showWidevine || live != null) return@LaunchedEffect
        val ticket = SpotifyTrackCheck(selection.song.id, account, watchPlayback.remoteEpoch)
        val report = withContext(Dispatchers.IO) { WatchDrmProbe.inspect() }
        currentCoroutineContext().ensureActive()
        if (current() && selection.showWidevine && ticket.current(selected?.song?.id,
                session.accountGeneration(), watchPlayback.remoteEpoch)) {
            selection.drmReport = report
        }
    }
    // Keep both positions composed while a song is open, without retaining any page data across accounts.
    val rootScroll = key(root) {
        if (searchMode != null) rememberBrowseColumn()
        else rememberResponsiveColumnState(contentPadding = { PaddingValues(8.dp, 24.dp) })
    }
    val detailScroll = detail?.let { list ->
        key(list) {
            rememberResponsiveColumnState(
                contentPadding = { PaddingValues(start = 2.dp, end = 2.dp, top = 8.dp, bottom = 52.dp) },
                verticalArrangement = Arrangement.spacedBy(6.dp)
            )
        }
    }
    if (song == null) {
        val returned = window.returnedRequest
        val outcome = returned?.watchResult
        LaunchedEffect(returned, outcome, visible) {
            if (visible && outcome != null && current() && window.returnedRequest === returned) {
                if (outcome != WatchStartResult.Playing && outcome != WatchStartResult.Changed) {
                    Toast.makeText(context, outcome.label, Toast.LENGTH_LONG).show()
                }
                window.returnedRequest = null
            }
        }
        fun select(seed: WatchQueueSeed) {
            if (stillCurrent()) {
                window.returnedRequest = null
                selected = SongSelection(seed, account)
            }
        }
        fun enqueueSong(track: SpotifyLibrarySong) {
            if (watchPlayback.queue.enqueue(track)) {
                Toast.makeText(context, "已加入队列", Toast.LENGTH_SHORT).show()
            } else {
                Toast.makeText(context, "请先在本机播放歌曲后再插队", Toast.LENGTH_SHORT).show()
            }
        }
        if (search != null && searchRoot) {
            MusicSearchRoute(
                state = search, column = rootScroll, session = session, library = client,
                visible = visible, current = ::stillCurrent,
                playingUrl = playingUrl, playingSlot = playingSlot,
                onSong = ::select, onEnqueue = ::enqueueSong, onCollection = ::show,
                onAccount = { leave(onAccount) }, onBack = ::back
            )
            return
        }
        val page = firstAlbums?.page ?: window.page
        val queuePage = remember(window, page) {
            if (page == null || source.isLibraryIndex()) null else WatchQueuePage.library(window.query, page)
        }
        val picker = remember(window, playPlayLibraryKey, visible) { CollectionPicker() }
        LifecycleEventEffect(Lifecycle.Event.ON_PAUSE) { picker.cancel() }
        val pending = picker.pending
        LaunchedEffect(picker, pending) {
            if (pending != null && queuePage != null) {
                picker.load(pending, queuePage, ::stillCurrent, resolveCollection)?.let(::select)
            }
        }
        CatalogRoute(
            query = window.query, page = page, queuePage = queuePage,
            error = firstAlbums?.error ?: window.error, refreshing = firstAlbums?.pending != null,
            column = detailScroll ?: rootScroll, playingUrl = playingUrl, playingSlot = playingSlot,
            visible = visible, picker = picker,
            onCollection = { shuffle -> if (queuePage != null && stillCurrent()) picker.start(shuffle) },
            show = { query ->
                if (firstAlbums != null && query == window.query) {
                    if (stillCurrent()) {
                        if (firstAlbums.access == AlbumAccess.READ) firstAlbums.refresh() else leave(onAccount)
                    }
                } else show(query)
            },
            select = { seed ->
                picker.cancel()
                select(seed)
            },
            onEnqueue = ::enqueueSong,
            onBack = ::back, onAccount = { leave(onAccount) },
            onPlayerSettings = { leave(onPlayPlaySettings) }, playerEnabled = playPlayState.enabled,
            onOpenSpotify = { if (current()) context.openSpotifyLink(source.webUrl) }
        )
        return
    }
    key(window, selection) {
        val detailScope = rememberCoroutineScope()
        val chooser = rememberResponsiveColumnState(
            contentPadding = { PaddingValues(start = 4.dp, end = 4.dp, top = 12.dp, bottom = 52.dp) },
            verticalArrangement = Arrangement.spacedBy(6.dp)
        )
        val colors = browseColors()
        val device = (check as? DeviceCheck.Active)?.device
        val remoteSource = when (remoteRequest?.binding?.origin) {
            LibraryOrigin.LOCAL -> "本机账号"
            LibraryOrigin.WEB -> "Web 账号"
            null -> "来源已变化"
        }
        fun requestDevices() {
            val epoch = watchPlayback.remoteEpoch ?: return
            if (!visible || selection.pending || selection.remote !== lookup || !sameRequest()) return
            if (remoteRequest?.song?.remoteUri == null) return
            val observer = when (remoteRequest.binding.origin) {
                LibraryOrigin.LOCAL -> ConnectObserver(connectTransport)
                LibraryOrigin.WEB -> null
            }
            selection.remote = ConnectLookup(epoch, observer)
        }
        val localAccess = router.watchAccess(selection.request)
        val localSession = live?.takeIf { it.source == WatchSource.PLAYPLAY && it.track.catalogTrackId == song.id }
        val watchResult = selection.watchResult
        LaunchedEffect(watchResult, visible, localSession?.id, localSession?.track?.phase) {
            if (watchResult == null || !visible || !stillCurrent()) return@LaunchedEffect
            // The live source may already be newer than the Compose snapshot.
            val resolved = watchChoiceStatus(watchResult, selection.watchSessionId, song.id, watchPlayback.active.value)
            if (resolved == WatchStartResult.Playing) finishChoice(true)
            else if (resolved != null) selection.watchResult = resolved
        }
        val cover = rememberSpotifyArtwork(song.coverUrl)
        Box(Modifier.fillMaxSize().background(SpotfurryColors.OledBlack)) {
            if (cover != null) {
                ArtworkImageBackground(
                    artwork = remember(cover) { cover.asPaintable() },
                    colorScheme = MaterialTheme.colorScheme.copy(
                        background = Color.Black, primaryContainer = Color.Transparent, onPrimary = Color.Black
                    )
                )
                Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.30f)))
            }
            ScreenScaffold(scrollState = chooser.state, timeText = {}) {
                ScalingLazyColumn(chooser) {
                    item(key = "artwork") {
                        val area = Modifier.size(58.dp).clip(RoundedCornerShape(6.dp))
                        if (cover != null) key(cover) { MediaArtwork(cover.asPaintable(), null, area) }
                        else Icon(Icons.Filled.Album.asPaintable(), null, area.padding(10.dp), tint = Color.White)
                    }
                    item(key = "metadata") {
                        Column(
                            Modifier.fillMaxWidth(.86f).padding(vertical = 2.dp),
                            horizontalAlignment = Alignment.CenterHorizontally
                        ) {
                            Text(
                                text = song.name,
                                color = Color.White,
                                fontSize = 15.5.sp,
                                lineHeight = 19.sp,
                                fontWeight = FontWeight.Bold,
                                textAlign = TextAlign.Center,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis
                            )
                            Text(
                                text = song.artists.ifBlank { "Spotify" },
                                color = SpotfurryColors.TextSecondary,
                                fontSize = 12.5.sp,
                                textAlign = TextAlign.Center,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                    if (selection.startingWatch) {
                        item(key = "spotify-watch") {
                            TextMediaDisplay(
                                title = if (localSession == null) "正在连接播放器" else "正在准备播放",
                                subtitle = "手表本机 · ${selection.order}"
                            )
                        }
                        return@ScalingLazyColumn
                    }
                    if (!selection.sending) {
                        if (watchResult != null || localAccess != SpotifyWatchAccess.READY) {
                            item(key = "spotify-watch-status") {
                                ResponsiveListHeader {
                                    Text(watchResult?.label ?: localAccess.label,
                                        color = SpotfurryColors.Amber, textAlign = TextAlign.Center)
                                }
                            }
                        }
                        if (localAccess == SpotifyWatchAccess.READY) {
                            item(key = "spotify-watch") {
                                Chip(
                                    label = when {
                                        watchResult != null -> "重试本机播放"
                                        live?.source == WatchSource.PLAYPLAY -> "在手表上换歌"
                                        else -> "在手表上播放"
                                    },
                                    secondaryLabel = selection.order,
                                    icon = Icons.Outlined.Watch.asPaintable(), colors = colors,
                                    onClick = {
                                        if (!selection.pending && stillCurrent()) {
                                            selection.remote = null
                                            selection.startingWatch = true
                                            selection.watchResult = null
                                            watchScope.launch {
                                                try {
                                                    val result = onPlayOnWatch(selection.request, ::stillCurrent)
                                                    currentCoroutineContext().ensureActive()
                                                    selection.watchSessionId = watchPlayback.active.value?.id
                                                    selection.watchResult = result
                                                } finally {
                                                    selection.startingWatch = false
                                                }
                                            }
                                        } else if (!selection.pending) {
                                            Toast.makeText(context, "页面已变化，请重新选择", Toast.LENGTH_SHORT).show()
                                        }
                                    }
                                )
                            }
                            if (live?.source == WatchSource.PLAYPLAY && song.playable) {
                                item(key = "spotify-watch-enqueue") {
                                    Chip(
                                        label = "加入播放队列",
                                        icon = Icons.AutoMirrored.Filled.QueueMusic.asPaintable(),
                                        colors = colors,
                                        onClick = {
                                            if (watchPlayback.queue.enqueue(song)) {
                                                Toast.makeText(context, "已加入队列", Toast.LENGTH_SHORT).show()
                                                selected = null
                                            } else {
                                                Toast.makeText(context, "当前无法加入队列", Toast.LENGTH_SHORT).show()
                                            }
                                        }
                                    )
                                }
                            }
                        }
                    }
                    item(key = "remote") {
                        if (selection.sending || status == Readiness.CHECKING) {
                            TextMediaDisplay(
                                title = if (selection.sending) "正在确认点播设备" else status.label,
                                subtitle = "远程设备"
                            )
                        } else if (status == Readiness.ON_DEMAND) {
                            Chip(
                                label = "在其他设备播放", secondaryLabel = "$remoteSource · 点按检查",
                                icon = Icons.Filled.Cast.asPaintable(), colors = colors, onClick = ::requestDevices,
                                enabled = visible && lookup == null
                            )
                        } else if (status == Readiness.BUSY) {
                            Text(
                                "停止本机播放后可遥控其他设备",
                                modifier = Modifier.fillMaxWidth(.82f).padding(top = 4.dp),
                                color = SpotfurryColors.TextSecondary,
                                fontSize = 11.5.sp,
                                textAlign = TextAlign.Center
                            )
                        } else if (status == Readiness.READY && device != null && lookup != null && remoteRequest != null) {
                            // A press begun on one device must not finish on its replacement, even with the same id.
                            key(lookup, device) {
                                fun sameTarget() = detailScope.isActive && lookupCurrent() && lookup.targets(device)
                                Chip(
                                    label = "在${device.name}上播放", secondaryLabel = "远程遥控",
                                    icon = Icons.Filled.Cast.asPaintable(), colors = colors, enabled = observing,
                                    onClick = {
                                        if (!selection.pending && sameTarget()) {
                                            selection.sending = true
                                            selection.watchResult = null
                                            detailScope.launch {
                                                try {
                                                    if (!sameTarget()) return@launch
                                                    val accepted = onPlayRemote(remoteRequest, device, lookup.observer, ::sameTarget)
                                                    currentCoroutineContext().ensureActive()
                                                    finishChoice(accepted && sameTarget())
                                                } finally {
                                                    selection.sending = false
                                                    if (selection.remote === lookup) selection.remote = null
                                                }
                                            }
                                        }
                                    }
                                )
                            }
                        } else {
                            val hint = if (check is DeviceCheck.Failed && status == Readiness.FAILED) check.message else status.hint
                            ResponsiveListHeader {
                                Text("${status.label}\n$hint", color = SpotfurryColors.Amber, textAlign = TextAlign.Center)
                            }
                        }
                    }
                    if (status == Readiness.SIGN_IN || status == Readiness.AUTHORIZE) {
                        item(key = "account") {
                            Chip("遥控账号与授权", { leave(onAccount) }, icon = Icons.Filled.AccountCircle.asPaintable(), colors = colors)
                        }
                    } else if (observing && status !in setOf(Readiness.CHECKING, Readiness.UNAVAILABLE, Readiness.BUSY) && !selection.sending) {
                        item(key = "refresh-device") {
                            Chip("重新检查设备", ::requestDevices,
                                icon = Icons.Filled.Refresh.asPaintable(), colors = colors)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun CatalogRoute(
    query: SpotifyLibraryQuery,
    page: SpotifyLibraryPage?,
    queuePage: WatchQueuePage?,
    error: String?,
    refreshing: Boolean,
    column: ScalingLazyColumnState,
    playingUrl: String?,
    playingSlot: Pair<String, Int>?,
    visible: Boolean,
    picker: CollectionPicker,
    onCollection: (Boolean) -> Unit,
    show: (SpotifyLibraryQuery) -> Unit,
    select: (WatchQueueSeed) -> Unit,
    onEnqueue: (SpotifyLibrarySong) -> Unit,
    onBack: () -> Unit,
    onAccount: () -> Unit,
    onPlayerSettings: () -> Unit,
    playerEnabled: Boolean,
    onOpenSpotify: () -> Unit
) {
    val source = query.source
    val playlist = source as? SpotifyLibraryPlaylist
    val album = source as? SpotifyLibraryAlbum
    val pending = picker.pending
    val failure = picker.failure
    // A page of removed or unavailable rows says nothing about the rest of the list.
    val canChoose = visible && queuePage != null && pending == null
    val cover = rememberSpotifyArtwork(album?.coverUrl ?: playlist?.let {
        it.coverUrl ?: page?.entries?.firstNotNullOfOrNull { row -> row as? SpotifyLibrarySong }?.coverUrl
    })
    val accent = remember(cover, source) {
        when {
            source.isLibraryIndex() -> Color.Black
            source == LikedSongs -> Color(0xFF6943C9)
            else -> cover?.let(::artworkAccent) ?: Color(0xFF484848)
        }
    }
    val colors = browseColors()
    val playingColors = ChipDefaults.chipColors(
        backgroundColor = Color.Transparent,
        contentColor = SpotfurryColors.Emerald,
        secondaryContentColor = SpotfurryColors.TextSecondary
    )
    val options = IconButtonDefaults.filledIconButtonColors(
        containerColor = SpotfurryColors.PillDark, contentColor = SpotfurryColors.TextSecondary
    )
    val description = page?.collectionSummary(query)
    val headerGlowAlpha by remember(column.state) {
        derivedStateOf {
            when (column.state.centerItemIndex) {
                0 -> 0.45f
                1 -> 0.36f
                2 -> 0.16f
                else -> 0f
            }
        }
    }
    ScreenScaffold(scrollState = column.state, timeText = {}) {
        ScalingLazyColumn(
            columnState = column,
            modifier = Modifier.background(Brush.verticalGradient(
                0f to accent.copy(alpha = headerGlowAlpha), .58f to Color.Black, 1f to Color.Black
            ))
        ) {
            if (source == SavedAlbums) {
                item(key = "albums") { DefaultEntityScreenHeader("已收藏的专辑") }
                if (query.offset == 0 && page != null && error == null) item(key = "refresh-albums") {
                    Chip(if (refreshing) "正在刷新…" else "刷新专辑", { show(query) },
                        secondaryLabel = page.total?.let { "共 $it 张" }, enabled = !refreshing,
                        icon = Icons.Filled.Refresh.asPaintable(), colors = colors)
                }
            } else if (source == Playlists) {
                item { DefaultEntityScreenHeader("歌单") }
                item {
                    Chip("已点赞的歌曲", { show(SpotifyLibraryQuery(LikedSongs, binding = query.binding)) },
                        icon = Icons.Filled.Favorite.asPaintable(), colors = colors)
                }
            } else {
                item(key = "art") {
                    val square = Modifier.size(60.dp).clip(RoundedCornerShape(4.dp))
                    when {
                        source == LikedSongs -> Icon(Icons.Filled.Favorite.asPaintable(), null,
                            square.background(likedGradient).padding(18.dp), tint = Color.White)
                        cover != null -> key(cover) { MediaArtwork(cover.asPaintable(), null, square) }
                        else -> Icon(Icons.Filled.Album.asPaintable(), null,
                            square.background(SpotfurryColors.SurfaceElevated).padding(10.dp), tint = Color.White)
                    }
                }
                item(key = "collection") {
                    Row(Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 6.dp),
                        horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                        PlayButton(
                            onClick = { onCollection(false) }, enabled = canChoose,
                            contentDescription = "从列表开头顺序播放，选择播放设备", modifier = Modifier.size(48.dp),
                            colors = IconButtonDefaults.filledIconButtonColors(
                                containerColor = SpotfurryColors.Emerald, contentColor = Color.Black
                            )
                        )
                        Column(Modifier.weight(1f)) {
                            Text(album?.name ?: playlist?.name ?: "已点赞的歌曲", color = Color.White, fontWeight = FontWeight.Bold,
                                fontSize = 16.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
                            if (album != null && album.artists.isNotBlank()) Text(album.artists,
                                color = SpotfurryColors.TextSecondary, fontSize = 12.sp, maxLines = 1,
                                overflow = TextOverflow.Ellipsis)
                            if (description != null) Text(description, color = SpotfurryColors.TextSecondary,
                                fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
                item(key = "actions") {
                    Row(Modifier.fillMaxWidth(.91f), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        MediaButton(
                            { onCollection(true) }, Icons.Filled.Shuffle, "随机播放整个列表，选择播放设备",
                            Modifier.weight(1f).height(46.dp), enabled = canChoose, colors = options,
                            iconSize = 24.dp, shape = RoundedCornerShape(50), buttonPadding = PaddingValues(vertical = 4.dp)
                        )
                        MediaButton(
                            { show(query) }, Icons.Filled.Refresh, "刷新列表",
                            Modifier.weight(1f).height(46.dp), colors = options, iconSize = 22.dp,
                            shape = RoundedCornerShape(50), buttonPadding = PaddingValues(vertical = 4.dp)
                        )
                    }
                }
                if (pending != null) item(key = "selecting") {
                    MessageMediaDisplay(message = if (pending.shuffle) "正在随机选歌…" else "正在查找首曲…")
                } else if (failure != null) item(key = "retry-selection") {
                    Chip(if (failure.shuffle) "重试随机播放" else "重试顺序播放", { onCollection(failure.shuffle) },
                        secondaryLabel = failure.message, enabled = canChoose,
                        icon = Icons.Filled.Refresh.asPaintable(), colors = colors)
                }
            }
            query.previous()?.let { previous ->
                item { Chip("上一页", { show(previous) }, icon = Icons.AutoMirrored.Filled.KeyboardArrowLeft.asPaintable(), colors = colors) }
            }
            when {
                error != null -> {
                    item { MessageMediaDisplay(message = error) }
                    item { Chip("重试", { show(query) }, icon = Icons.Filled.Refresh.asPaintable(), colors = colors) }
                    item { Chip("检查账号权限", onAccount, icon = Icons.Filled.AccountCircle.asPaintable(), colors = colors) }
                    if (playerEnabled) item {
                        Chip("本机播放设置", onPlayerSettings, icon = Icons.Filled.Settings.asPaintable(), colors = colors)
                    }
                }
                page == null -> item { MessageMediaDisplay(message = "正在加载…") }
                page.entries.isEmpty() -> item {
                    val emptyIndex = query.offset == 0 && page.emptyFirstPage
                    MessageMediaDisplay(message = when {
                        emptyIndex && source == Playlists -> "暂无其他歌单"
                        emptyIndex && source == SavedAlbums -> "尚未收藏专辑"
                        else -> "本页暂无内容"
                    })
                }
                else -> page.entries.forEachIndexed { index, entry ->
                    val slot = "slot-${query.offset + index}"
                    item(key = slot) {
                        when (entry) {
                            is SpotifyLibraryAlbum -> AlbumRow(entry, column.state, slot, visible) {
                                show(SpotifyLibraryQuery(entry, binding = page.binding))
                            }
                            is SpotifyLibraryPlaylist -> {
                                val image = rememberSpotifyArtwork(entry.coverUrl)
                                Chip(
                                    label = entry.name, onClick = { show(SpotifyLibraryQuery(entry, binding = page.binding)) },
                                    colors = colors, largeIcon = true,
                                    icon = {
                                        val square = Modifier.size(48.dp).clip(RoundedCornerShape(4.dp))
                                        if (image != null) key(image) {
                                            MediaArtwork(image.asPaintable(), null, square)
                                        } else Icon(Icons.AutoMirrored.Filled.QueueMusic.asPaintable(), null,
                                            square.background(SpotfurryColors.PillDark).padding(12.dp),
                                            tint = SpotfurryColors.TextSecondary)
                                    }
                                )
                            }
                            is SpotifyLibrarySong -> {
                                val active = queuePage?.matchesPlayback(entry, index, playingUrl, playingSlot) == true
                                val artist = entry.artists.ifBlank { "Spotify" }
                                val subtitle = if (entry.playable) artist else "暂不可播放 · $artist"
                                SwipeToQueueRow(enabled = entry.playable, onEnqueue = { onEnqueue(entry) }) {
                                    Chip(
                                        label = {
                                            Text(
                                                text = entry.name,
                                                color = if (active) SpotfurryColors.Emerald else Color.White,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                                fontWeight = FontWeight.Medium
                                            )
                                        },
                                        onClick = { if (entry.playable) queuePage?.select(index)?.let(select) },
                                        enabled = entry.playable && queuePage != null,
                                        secondaryLabel = {
                                            TrackSubtitleRow(text = subtitle, explicit = entry.explicit)
                                        },
                                        colors = if (active) playingColors else colors,
                                        modifier = if (active) Modifier.semantics { stateDescription = "正在播放" } else Modifier
                                    )
                                }
                            }
                            null -> MessageMediaDisplay(message = "第 ${query.offset + index + 1} 项不可用")
                        }
                    }
                }
            }
            if (page?.limited == true) item {
                MessageMediaDisplay(message = "只显示部分歌单 · 已达扫描上限")
            }
            page?.next?.let { next ->
                item { Chip("下一页", { show(next) }, icon = Icons.AutoMirrored.Filled.KeyboardArrowRight.asPaintable(), colors = colors) }
            }
            if (source.isLibraryIndex() && page != null && !(source == SavedAlbums && query.offset == 0)) {
                item { Chip("刷新本页", { show(query) }, icon = Icons.Filled.Refresh.asPaintable(), colors = colors) }
            }
        }
    }
}

/** A partial page or removed item cannot tell us the duration of the whole collection. */
internal fun SpotifyLibraryPage.collectionSummary(query: SpotifyLibraryQuery): String {
    val durations = entries.mapNotNull { (it as? SpotifyLibrarySong)?.durationMs?.takeIf { ms -> ms > 0 } }
    val complete = query.offset == 0 && next == null && total == entries.size && durations.size == total
    return when {
        complete && durations.isNotEmpty() -> "${(durations.sumOf { it.toLong() } / 60_000L).coerceAtLeast(1)} 分钟"
        total != null -> "$total 首"
        else -> "第 ${query.pageNumber} 页"
    }
}

private fun Context.openSpotifyLink(url: String) {
    // On API 30+ resolveActivity can hide installed handlers. Check availability
    // by dispatching only on the user's tap and handling a missing/blocked app.
    val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).addCategory(Intent.CATEGORY_BROWSABLE)
    try {
        startActivity(intent)
    } catch (_: ActivityNotFoundException) {
        Toast.makeText(this, "手表上没有可打开 Spotify 链接的应用", Toast.LENGTH_SHORT).show()
    } catch (_: SecurityException) {
        Toast.makeText(this, "系统不允许打开 Spotify 链接", Toast.LENGTH_SHORT).show()
    }
}

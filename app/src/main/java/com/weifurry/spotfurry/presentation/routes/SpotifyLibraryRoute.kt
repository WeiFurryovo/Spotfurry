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
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.automirrored.filled.QueueMusic
import androidx.compose.material.icons.filled.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.wear.compose.foundation.lazy.TransformingLazyColumn
import androidx.wear.compose.foundation.lazy.TransformingLazyColumnState
import androidx.wear.compose.material3.EdgeButton
import androidx.wear.compose.material3.EdgeButtonSize
import androidx.wear.compose.material3.IconButtonDefaults
import androidx.wear.compose.material3.ListHeader
import androidx.wear.compose.material3.ListHeaderDefaults
import androidx.wear.compose.material3.ScreenScaffold
import androidx.wear.compose.material3.Text
import androidx.wear.compose.material3.lazy.rememberTransformationSpec
import com.google.android.horologist.compose.layout.ScalingLazyColumn
import com.google.android.horologist.compose.layout.ScalingLazyColumnState
import com.google.android.horologist.compose.layout.rememberResponsiveColumnState
import com.google.android.horologist.compose.material.Chip
import com.google.android.horologist.compose.material.Icon
import com.google.android.horologist.images.base.paintable.BitmapPaintable.Companion.asPaintable
import com.google.android.horologist.images.base.paintable.ImageVectorPaintable.Companion.asPaintable
import com.google.android.horologist.media.ui.material3.components.MediaArtwork
import com.google.android.horologist.media.ui.material3.components.controls.MediaButton
import com.google.android.horologist.media.ui.material3.components.controls.PlayButton
import com.google.android.horologist.media.ui.material3.components.display.MessageMediaDisplay
import com.google.android.horologist.media.ui.material3.screens.entity.DefaultEntityScreenHeader
import com.weifurry.spotfurry.data.spotify.SpotifyLibraryClient
import com.weifurry.spotfurry.data.spotify.SpotifyLibraryPage
import com.weifurry.spotfurry.data.spotify.SpotifyLibraryPlaylist
import com.weifurry.spotfurry.data.spotify.SpotifyLibraryQuery
import com.weifurry.spotfurry.data.spotify.SpotifyLibrarySong
import com.weifurry.spotfurry.data.spotify.SpotifyLibrarySource.LikedSongs
import com.weifurry.spotfurry.data.spotify.SpotifyLibrarySource.Playlists
import com.weifurry.spotfurry.data.spotify.SpotifyPlaybackClient
import com.weifurry.spotfurry.data.spotify.SpotifySession
import com.weifurry.spotfurry.data.spotify.spotifyHint
import com.weifurry.spotfurry.data.spotify.spotifyLibraryHint
import com.weifurry.spotfurry.diagnostics.WatchDrmProbe
import com.weifurry.spotfurry.diagnostics.WatchDrmReport
import com.weifurry.spotfurry.playback.DeviceCheck
import com.weifurry.spotfurry.playback.Readiness
import com.weifurry.spotfurry.playback.RemoteDevice
import com.weifurry.spotfurry.playback.SpotifySelection
import com.weifurry.spotfurry.playback.SpotifyTrackRouter
import com.weifurry.spotfurry.playback.SpotifyWatchAccess
import com.weifurry.spotfurry.playback.playbackAccess
import com.weifurry.spotfurry.playback.readiness
import com.weifurry.spotfurry.playback.watchPlayback
import com.weifurry.spotfurry.presentation.components.BannerTone
import com.weifurry.spotfurry.presentation.components.InfoBanner
import com.weifurry.spotfurry.presentation.components.MenuTile
import com.weifurry.spotfurry.presentation.components.SpotifyAttribution
import com.weifurry.spotfurry.presentation.components.SpotifyCover
import com.weifurry.spotfurry.presentation.components.TileTone
import com.weifurry.spotfurry.presentation.components.artworkAccent
import com.weifurry.spotfurry.presentation.components.rememberSpotifyArtwork
import com.weifurry.spotfurry.presentation.theme.SpotfurryColors
import com.weifurry.spotfurry.widevine.SpotifyTrackCheck
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

// At most one window per level, held in composition only. Returning from a song
// or a playlist restores the scroll position without fetching the parent again.
private class LibraryWindow(val query: SpotifyLibraryQuery) {
    var page by mutableStateOf<SpotifyLibraryPage?>(null)
    var error by mutableStateOf<String?>(null)
}

// Each opening gets a new identity, even when the user reselects the same row.
private class SongSelection(val song: SpotifyLibrarySong, account: Long) {
    val request = SpotifySelection(song, account)
    var sending by mutableStateOf(false)
    var showWidevine by mutableStateOf(false)
    var drmReport by mutableStateOf<WatchDrmReport?>(null)
    var check by mutableStateOf<DeviceCheck>(DeviceCheck.Checking)
    var refresh by mutableStateOf(0)
}

@Composable
internal fun SpotifyLibraryRoute(
    initialSource: com.weifurry.spotfurry.data.spotify.SpotifyLibrarySource,
    playingUrl: String?,
    session: SpotifySession,
    client: SpotifyLibraryClient,
    onBack: () -> Unit,
    onAccount: () -> Unit,
    onPlayPlaySettings: () -> Unit = onAccount,
    playbackClient: SpotifyPlaybackClient,
    interactive: Boolean,
    router: SpotifyTrackRouter,
    onPlayOnWatch: (SpotifySelection, () -> Boolean) -> Unit,
    onPlayRemote: suspend (SpotifySelection, RemoteDevice, () -> Boolean) -> Unit
) {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    // Capture this composition's value; old callbacks must not follow a replacement account.
    val account = session.accountChanges.collectAsStateWithLifecycle().value
    val playPlayState by com.weifurry.spotfurry.playplay.PlayPlayStateBus.flow.collectAsStateWithLifecycle()
    val playPlayLibraryKey = playPlayState.enabled && playPlayState.authorized
    var root by remember(session, client, account, playPlayLibraryKey) { mutableStateOf(LibraryWindow(SpotifyLibraryQuery())) }
    var detail by remember(session, client, account, playPlayLibraryKey) {
        mutableStateOf(initialSource.takeUnless { it == Playlists }?.let { LibraryWindow(SpotifyLibraryQuery(it)) })
    }
    var selected by remember(session, client, account, playPlayLibraryKey) { mutableStateOf<SongSelection?>(null) }
    var leaving by remember(session, client) { mutableStateOf(false) }
    val window = detail ?: root
    val selection = selected
    val song = selection?.song
    val source = window.query.source

    fun current() = !leaving && account == session.accountGeneration() &&
        window === (detail ?: root) && selection === selected &&
        lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)

    fun show(query: SpotifyLibraryQuery) {
        if (!current()) return
        if (query.source == Playlists) root = LibraryWindow(query) else detail = LibraryWindow(query)
    }

    fun leave(action: () -> Unit) {
        if (!current()) return
        // The same session object can be signed into another account while away.
        leaving = true
        selected = null
        detail = null
        root = LibraryWindow(SpotifyLibraryQuery())
        action()
    }

    fun back() {
        if (!current()) return
        when {
            song != null -> selected = null
            detail != null && initialSource == Playlists -> detail = null
            else -> leave(onBack)
        }
    }

    BackHandler(enabled = detail != null, onBack = ::back)
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { leaving = false }
    LaunchedEffect(lifecycle, window, leaving) {
        if (leaving || window.page != null || window.error != null) return@LaunchedEffect
        lifecycle.currentStateFlow.first { it.isAtLeast(Lifecycle.State.RESUMED) }
        val result = client.load(session, window.query)
        currentCoroutineContext().ensureActive()
        if (leaving || window !== (detail ?: root)) return@LaunchedEffect
        result.onSuccess { window.page = it }.onFailure { window.error = it.spotifyLibraryHint() }
    }

    if (leaving) return
    val lifecycleState by lifecycle.currentStateFlow.collectAsState()
    val live by watchPlayback.active.collectAsStateWithLifecycle()
    val visible = interactive && lifecycleState.isAtLeast(Lifecycle.State.RESUMED)
    val access = remember(session, account, selection, selection?.refresh, visible) { session.playbackAccess() }
    val eligible = readiness(access, live != null, song?.remoteUri != null, DeviceCheck.Checking)
    LaunchedEffect(selection, selection?.refresh, visible, eligible, account) {
        if (selection == null) return@LaunchedEffect
        selection.check = DeviceCheck.Checking
        if (!visible || eligible != Readiness.CHECKING) return@LaunchedEffect
        val result = session.authorized(com.weifurry.spotfurry.data.spotify.READ_PLAYBACK, playbackClient::checkDevice)
        currentCoroutineContext().ensureActive()
        if (current()) selection.check = result.getOrElse { DeviceCheck.Failed(it.spotifyHint()) }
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
    val spec = rememberTransformationSpec()
    // Keep both positions composed while a song is open, without retaining any page data across accounts.
    val rootScroll = key(root) { rememberResponsiveColumnState(contentPadding = { PaddingValues(8.dp, 24.dp) }) }
    val detailScroll = detail?.let { list ->
        key(list) {
            rememberResponsiveColumnState(
                contentPadding = { PaddingValues(start = 2.dp, end = 2.dp, top = 8.dp, bottom = 52.dp) },
                verticalArrangement = Arrangement.spacedBy(6.dp)
            )
        }
    }
    if (song == null) {
        CatalogRoute(
            window = window, column = detailScroll ?: rootScroll, playingUrl = playingUrl,
            show = ::show, select = { if (current()) selected = SongSelection(it, account) },
            onBack = ::back, onAccount = { leave(onAccount) },
            onPlayerSettings = { leave(onPlayPlaySettings) }, playerEnabled = playPlayState.enabled,
            onOpenSpotify = { if (current()) context.openSpotifyLink(source.webUrl) }
        )
        return
    }
    val scroll = remember(song) { TransformingLazyColumnState() }
    val title = "歌曲详情"
    key(window, selection) {
        val detailScope = rememberCoroutineScope()
        ScreenScaffold(
            scrollState = scroll,
            edgeButton = {
                EdgeButton(onClick = ::back, buttonSize = EdgeButtonSize.ExtraSmall) { Text("返回") }
            }
        ) { padding ->
            TransformingLazyColumn(state = scroll, contentPadding = padding) {
                item(key = "header") {
                    ListHeader(
                        modifier = Modifier.fillMaxWidth().minimumVerticalContentPadding(
                            ListHeaderDefaults.minimumTopListContentPadding
                        )
                    ) {
                        SpotifyAttribution(Modifier.padding(end = 12.dp))
                        Text(title)
                    }
                }
                if (song.coverUrl != null) {
                    item(key = "artwork") { SpotifyCover(song.coverUrl, song.webUrl) }
                }
                item(key = "metadata") {
                    InfoBanner(
                        title = song.name,
                        body = song.artists.ifBlank { "Spotify" },
                        tone = BannerTone.NEUTRAL
                    )
                }
                val uri = song.remoteUri
                val check = selection.check
                val device = (check as? DeviceCheck.Active)?.device
                val status = readiness(access, live != null, uri != null, check)
                val localAccess = router.watchAccess(selection.request)
                if (localAccess == SpotifyWatchAccess.READY && !selection.sending) {
                    item(key = "spotify-watch") {
                        MenuTile(
                            title = localAccess.label, subtitle = "Spotify · PlayPlay v5 本机", icon = Icons.Filled.MusicNote,
                            tone = TileTone.PRIMARY, onClick = {
                                if (current() && visible && !selection.sending) {
                                    onPlayOnWatch(selection.request, ::current)
                                }
                            }, transformationSpec = spec
                        )
                    }
                }
                item(key = "remote") {
                    if (selection.sending || status == Readiness.CHECKING) {
                        InfoBanner(if (selection.sending) "正在确认点播设备" else status.label, "Spotify 遥控 · 手表不出声")
                    } else if (status == Readiness.READY && device != null && uri != null) {
                        MenuTile(
                            title = "在${device.name}上点播",
                            subtitle = "Spotify 遥控 · 手表不出声",
                            icon = Icons.Filled.Cast,
                            tone = TileTone.PRIMARY,
                            onClick = {
                                if (current() && visible && !selection.sending && selection.check === check) {
                                    selection.sending = true
                                    detailScope.launch {
                                        try {
                                            onPlayRemote(selection.request, device, ::current)
                                        } finally {
                                            selection.sending = false
                                            if (current()) selection.refresh++
                                        }
                                    }
                                }
                            },
                            transformationSpec = spec
                        )
                    } else {
                        InfoBanner(status.label, (check as? DeviceCheck.Failed)?.message ?: status.hint, BannerTone.WARNING)
                    }
                }
                if (status == Readiness.SIGN_IN || status == Readiness.AUTHORIZE) {
                    item(key = "account") {
                        MenuTile(title = "遥控账号与授权", icon = Icons.Filled.AccountCircle,
                            onClick = { leave(onAccount) }, transformationSpec = spec)
                    }
                } else if (status !in setOf(Readiness.CHECKING, Readiness.UNAVAILABLE, Readiness.BUSY) && !selection.sending) {
                    item(key = "refresh-device") {
                        MenuTile(title = "重新检查设备", icon = Icons.Filled.Refresh,
                            onClick = { if (current()) selection.refresh++ }, transformationSpec = spec)
                    }
                }
                item(key = "widevine-access") {
                    MenuTile(
                        title = "本机播放与 DRM",
                        subtitle = "${localAccess.label} · ${if (selection.showWidevine) "收起" else "展开"}",
                        tone = TileTone.SUBTLE,
                        onClick = {
                            if (current() && visible) selection.showWidevine = !selection.showWidevine
                        },
                        transformationSpec = spec
                    )
                }
                if (selection.showWidevine) {
                    item(key = "widevine-detail") {
                        InfoBanner(song.name, localAccess.detail)
                    }
                    item(key = "widevine-device") {
                        val hardware = if (live != null) "本机正在播放，暂不检查" else
                            selection.drmReport?.summary() ?: "正在读取系统能力…"
                        InfoBanner("本机系统能力", hardware)
                    }
                }
                item(key = "spotify-link") {
                    MenuTile(
                        title = "在 Spotify 中打开",
                        subtitle = "查看原始内容",
                        icon = Icons.AutoMirrored.Filled.OpenInNew,
                        tone = TileTone.SUBTLE,
                        onClick = {
                            if (current()) context.openSpotifyLink(song.webUrl)
                        },
                        transformationSpec = spec
                    )
                }
            }
        }
    }
}

@Composable
private fun CatalogRoute(
    window: LibraryWindow,
    column: ScalingLazyColumnState,
    playingUrl: String?,
    show: (SpotifyLibraryQuery) -> Unit,
    select: (SpotifyLibrarySong) -> Unit,
    onBack: () -> Unit,
    onAccount: () -> Unit,
    onPlayerSettings: () -> Unit,
    playerEnabled: Boolean,
    onOpenSpotify: () -> Unit
) {
    val query = window.query
    val source = query.source
    val page = window.page
    val error = window.error
    val playlist = source as? SpotifyLibraryPlaylist
    val songs = page?.entries.orEmpty().filterIsInstance<SpotifyLibrarySong>()
    val playable = songs.filter { it.playable }
    val cover = rememberSpotifyArtwork(playlist?.coverUrl ?: songs.firstOrNull()?.coverUrl)
    val accent = remember(cover, source) {
        when {
            source == Playlists -> Color.Black
            source == LikedSongs -> Color(0xFF6943C9)
            else -> cover?.let(::artworkAccent) ?: Color(0xFF484848)
        }
    }
    val colors = browseColors()
    val options = IconButtonDefaults.filledIconButtonColors(
        containerColor = SpotfurryColors.SurfaceElevated, contentColor = SpotfurryColors.TextSecondary
    )
    val description = page?.collectionSummary(query)
    ScreenScaffold(scrollState = column.state, timeText = {}) {
        ScalingLazyColumn(
            columnState = column,
            modifier = Modifier.background(Brush.verticalGradient(
                0f to accent.copy(alpha = .45f), .62f to Color.Black, 1f to Color.Black
            ))
        ) {
            if (source == Playlists) {
                item { DefaultEntityScreenHeader("歌单") }
                item {
                    Chip("已点赞的歌曲", { show(SpotifyLibraryQuery(LikedSongs)) },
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
                            onClick = { playable.firstOrNull()?.let(select) }, enabled = playable.isNotEmpty(),
                            contentDescription = "选择本页首曲的播放设备", modifier = Modifier.size(48.dp),
                            colors = IconButtonDefaults.filledIconButtonColors(
                                containerColor = SpotfurryColors.Emerald, contentColor = Color.Black
                            )
                        )
                        Column(Modifier.weight(1f)) {
                            Text(playlist?.name ?: "已点赞的歌曲", color = Color.White, fontWeight = FontWeight.Bold,
                                fontSize = 16.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
                            if (description != null) Text(description, color = SpotfurryColors.TextSecondary,
                                fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
                item(key = "actions") {
                    Row(Modifier.fillMaxWidth(.91f), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        MediaButton(
                            { playable.randomOrNull()?.let(select) }, Icons.Filled.Shuffle, "随机选择本页一首歌",
                            Modifier.weight(1f).height(48.dp), enabled = playable.isNotEmpty(), colors = options,
                            iconSize = 26.dp, shape = RoundedCornerShape(50), buttonPadding = PaddingValues(vertical = 4.dp)
                        )
                        MediaButton(
                            onOpenSpotify, Icons.AutoMirrored.Filled.OpenInNew, "在 Spotify 中打开",
                            Modifier.weight(1f).height(48.dp), colors = options, iconSize = 24.dp,
                            shape = RoundedCornerShape(50), buttonPadding = PaddingValues(vertical = 4.dp)
                        )
                    }
                }
            }
            query.previous()?.let { previous ->
                item { Chip("上一页", { show(previous) }, icon = Icons.AutoMirrored.Filled.KeyboardArrowLeft.asPaintable(), colors = colors) }
            }
            when {
                error != null -> {
                    item { MessageMediaDisplay(message = error) }
                    item { Chip("重试", { show(query) }, icon = Icons.Filled.Refresh.asPaintable(), colors = colors) }
                    item { Chip("账号 / 重新授权", onAccount, icon = Icons.Filled.AccountCircle.asPaintable(), colors = colors) }
                    if (playerEnabled) item { Chip("本机播放设置", onPlayerSettings, icon = Icons.Filled.Settings.asPaintable(), colors = colors) }
                }
                page == null -> item { MessageMediaDisplay(message = "正在加载…") }
                page.entries.isEmpty() -> item { MessageMediaDisplay(message = "本页暂无内容") }
                else -> page.entries.forEachIndexed { index, entry ->
                    item(key = "slot-${query.offset + index}") {
                        when (entry) {
                            is SpotifyLibraryPlaylist -> {
                                val image = rememberSpotifyArtwork(entry.coverUrl)
                                Chip(
                                    label = entry.name, onClick = { show(SpotifyLibraryQuery(entry)) },
                                    colors = colors, largeIcon = true,
                                    icon = {
                                        if (image != null) key(image) {
                                            MediaArtwork(image.asPaintable(), null, Modifier.size(42.dp).clip(RoundedCornerShape(4.dp)))
                                        } else Icon(Icons.AutoMirrored.Filled.QueueMusic.asPaintable(), null, Modifier.size(38.dp))
                                    }
                                )
                            }
                            is SpotifyLibrarySong -> Chip(
                                label = entry.name, onClick = { select(entry) },
                                secondaryLabel = if (entry.playable) entry.artists.ifBlank { "Spotify" }
                                    else "暂不可播放 · ${entry.artists}",
                                colors = browseColors(entry.webUrl == playingUrl)
                            )
                            null -> MessageMediaDisplay(message = "第 ${query.offset + index + 1} 项不可用")
                        }
                    }
                }
            }
            page?.next?.let { next ->
                item { Chip("下一页", { show(next) }, icon = Icons.AutoMirrored.Filled.KeyboardArrowRight.asPaintable(), colors = colors) }
            }
            if (page != null) {
                item { Chip("刷新本页", { show(query) }, secondaryLabel = "第 ${query.pageNumber} 页",
                    icon = Icons.Filled.Refresh.asPaintable(), colors = colors) }
            }
            item { Chip("在 Spotify 中打开", onOpenSpotify, icon = { SpotifyAttribution() }, colors = colors) }
            item { Chip("返回", onBack, icon = Icons.AutoMirrored.Filled.KeyboardArrowLeft.asPaintable(), colors = colors) }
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

package com.weifurry.spotfurry.presentation.routes

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.automirrored.filled.QueueMusic
import androidx.compose.material.icons.filled.AccountCircle
import androidx.compose.material.icons.filled.Cast
import androidx.compose.material.icons.filled.CloudQueue
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.Headphones
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Security
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.wear.compose.foundation.lazy.TransformingLazyColumn
import androidx.wear.compose.foundation.lazy.TransformingLazyColumnScope
import androidx.wear.compose.foundation.lazy.TransformingLazyColumnState
import androidx.wear.compose.material3.EdgeButton
import androidx.wear.compose.material3.EdgeButtonSize
import androidx.wear.compose.material3.ListHeader
import androidx.wear.compose.material3.ListHeaderDefaults
import androidx.wear.compose.material3.ScreenScaffold
import androidx.wear.compose.material3.Text
import androidx.wear.compose.material3.lazy.TransformationSpec
import androidx.wear.compose.material3.lazy.rememberTransformationSpec
import com.weifurry.spotfurry.data.spotify.SpotifyLibraryClient
import com.weifurry.spotfurry.data.spotify.SpotifyLibraryPage
import com.weifurry.spotfurry.data.spotify.SpotifyLibraryPlaylist
import com.weifurry.spotfurry.data.spotify.SpotifyLibraryQuery
import com.weifurry.spotfurry.data.spotify.SpotifyLibrarySong
import com.weifurry.spotfurry.data.spotify.SpotifyLibrarySource.LikedSongs
import com.weifurry.spotfurry.data.spotify.SpotifyLibrarySource.Playlists
import com.weifurry.spotfurry.data.spotify.SpotifySession
import com.weifurry.spotfurry.data.spotify.spotifyLibraryHint
import com.weifurry.spotfurry.presentation.components.BannerTone
import com.weifurry.spotfurry.presentation.components.InfoBanner
import com.weifurry.spotfurry.presentation.components.MenuTile
import com.weifurry.spotfurry.presentation.components.TileTone
import com.weifurry.spotfurry.spotifynative.NativeTrackItem
import com.weifurry.spotfurry.spotifysoloist.SoloistTrackItem
import com.weifurry.spotfurry.spotifywidevine.WidevineTrackItem
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

// At most one window per level, held in composition only. Returning from a song
// or a playlist restores the scroll position without fetching the parent again.
private class LibraryWindow(val query: SpotifyLibraryQuery) {
    val scroll = TransformingLazyColumnState()
    var page by mutableStateOf<SpotifyLibraryPage?>(null)
    var error by mutableStateOf<String?>(null)
}

// Each opening gets a new identity, even when the user reselects the same row.
private class SongSelection(val song: SpotifyLibrarySong) {
    var sending by mutableStateOf(false)
}

@Composable
internal fun SpotifyLibraryRoute(
    session: SpotifySession,
    client: SpotifyLibraryClient,
    onBack: () -> Unit,
    onAccount: () -> Unit,
    onPlayRemote: suspend (String, () -> Boolean) -> Unit,
    onPlaySoloist: (List<SoloistTrackItem>, Int) -> Unit = { _, _ -> },
    onPlayNative: (List<NativeTrackItem>, Int) -> Unit = { _, _ -> },
    onPlayWidevine: (List<WidevineTrackItem>, Int) -> Unit = { _, _ -> }
) {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var root by remember(session, client) { mutableStateOf(LibraryWindow(SpotifyLibraryQuery())) }
    var detail by remember(session, client) { mutableStateOf<LibraryWindow?>(null) }
    var selected by remember(session, client) { mutableStateOf<SongSelection?>(null) }
    var leaving by remember(session, client) { mutableStateOf(false) }
    val window = detail ?: root
    val selection = selected
    val song = selection?.song
    val source = window.query.source

    fun current() = !leaving && window === (detail ?: root) && selection === selected &&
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
            detail != null -> detail = null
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
    val spec = rememberTransformationSpec()
    val scroll = if (song == null) window.scroll else remember(song) { TransformingLazyColumnState() }
    val title = when {
        song != null -> "歌曲详情"
        source == Playlists -> "我的歌单"
        source == LikedSongs -> "已喜欢的歌曲"
        else -> "歌单曲目"
    }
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
                        SpotifyAttribution()
                        Text(title)
                    }
                }
                if (song != null) {
                    item(key = "metadata") {
                        InfoBanner(
                            title = song.name,
                            body = song.artists.ifBlank { "Spotify" },
                            tone = BannerTone.NEUTRAL
                        )
                    }
                    val uri = song.remoteUri
                    if (uri != null) {
                        item(key = "soloist") {
                            MenuTile(
                                title = "云端 Soloist 播放",
                                subtitle = "个人服务器 · 官方引擎直出声音",
                                icon = Icons.Filled.CloudQueue,
                                tone = TileTone.PRIMARY,
                                onClick = {
                                    if (current()) {
                                        val pageSongs =
                                            window.page
                                                ?.entries
                                                ?.filterIsInstance<SpotifyLibrarySong>()
                                                ?.mapNotNull { entry ->
                                                    entry.remoteUri?.let { entryUri ->
                                                        SoloistTrackItem(
                                                            uri = entryUri,
                                                            title = entry.name,
                                                            artist = entry.artists.ifBlank { "Spotify" }
                                                        )
                                                    }
                                                }
                                                .orEmpty()
                                        val queue =
                                            if (pageSongs.any { it.uri == uri }) {
                                                pageSongs
                                            } else {
                                                listOf(
                                                    SoloistTrackItem(
                                                        uri = uri,
                                                        title = song.name,
                                                        artist = song.artists.ifBlank { "Spotify" }
                                                    )
                                                )
                                            }
                                        val index = queue.indexOfFirst { it.uri == uri }.coerceAtLeast(0)
                                        onPlaySoloist(queue, index)
                                    }
                                },
                                transformationSpec = spec
                            )
                        }
                        item(key = "native") {
                            MenuTile(
                                title = "手表独立播放",
                                subtitle = "librespot · Premium 免 Widevine",
                                icon = Icons.Filled.Headphones,
                                tone = TileTone.DEFAULT,
                                onClick = {
                                    if (current()) {
                                        val pageSongs =
                                            window.page
                                                ?.entries
                                                ?.filterIsInstance<SpotifyLibrarySong>()
                                                ?.mapNotNull { entry ->
                                                    entry.remoteUri?.let { entryUri ->
                                                        NativeTrackItem(
                                                            uri = entryUri,
                                                            title = entry.name,
                                                            artist = entry.artists.ifBlank { "Spotify" }
                                                        )
                                                    }
                                                }
                                                .orEmpty()
                                        val queue =
                                            if (pageSongs.any { it.uri == uri }) {
                                                pageSongs
                                            } else {
                                                listOf(
                                                    NativeTrackItem(
                                                        uri = uri,
                                                        title = song.name,
                                                        artist = song.artists.ifBlank { "Spotify" }
                                                    )
                                                )
                                            }
                                        val index = queue.indexOfFirst { it.uri == uri }.coerceAtLeast(0)
                                        onPlayNative(queue, index)
                                    }
                                },
                                transformationSpec = spec
                            )
                        }
                        item(key = "widevine") {
                            MenuTile(
                                title = "Widevine 播放",
                                subtitle = "免费/付费通用 · 需系统 Widevine",
                                icon = Icons.Filled.Security,
                                tone = TileTone.INFO,
                                onClick = {
                                    if (current()) {
                                        val pageSongs =
                                            window.page
                                                ?.entries
                                                ?.filterIsInstance<SpotifyLibrarySong>()
                                                ?.mapNotNull { entry ->
                                                    entry.remoteUri?.let { entryUri ->
                                                        WidevineTrackItem(
                                                            uri = entryUri,
                                                            title = entry.name,
                                                            artist = entry.artists.ifBlank { "Spotify" }
                                                        )
                                                    }
                                                }
                                                .orEmpty()
                                        val queue =
                                            if (pageSongs.any { it.uri == uri }) {
                                                pageSongs
                                            } else {
                                                listOf(
                                                    WidevineTrackItem(
                                                        uri = uri,
                                                        title = song.name,
                                                        artist = song.artists.ifBlank { "Spotify" }
                                                    )
                                                )
                                            }
                                        val index = queue.indexOfFirst { it.uri == uri }.coerceAtLeast(0)
                                        onPlayWidevine(queue, index)
                                    }
                                },
                                transformationSpec = spec
                            )
                        }
                    }
                    item(key = "remote") {
                        if (uri == null) {
                            InfoBanner(
                                title = "暂不可播放",
                                body = "请在 Spotify 中查看",
                                tone = BannerTone.WARNING
                            )
                        } else {
                            MenuTile(
                                title = if (selection.sending) "正在点播…" else "在播放设备上点播",
                                subtitle = "Spotify 遥控 · 手表不出声",
                                icon = Icons.Filled.Cast,
                                tone = TileTone.DEFAULT,
                                onClick = {
                                    if (current() && !selection.sending) {
                                        selection.sending = true
                                        detailScope.launch {
                                            try {
                                                onPlayRemote(uri, ::current)
                                            } finally {
                                                selection.sending = false
                                            }
                                        }
                                    }
                                },
                                transformationSpec = spec
                            )
                        }
                    }
                } else {
                    libraryItems(window, spec, ::show, { if (current()) selected = SongSelection(it) }, { leave(onAccount) })
                }
                item(key = "spotify-link") {
                    MenuTile(
                        title = "在 Spotify 中打开",
                        subtitle = "查看原始内容",
                        icon = Icons.AutoMirrored.Filled.OpenInNew,
                        tone = TileTone.SUBTLE,
                        onClick = {
                            if (current()) context.openSpotifyLink(song?.webUrl ?: source.webUrl)
                        },
                        transformationSpec = spec
                    )
                }
            }
        }
    }
}

private fun TransformingLazyColumnScope.libraryItems(
    window: LibraryWindow,
    spec: TransformationSpec,
    show: (SpotifyLibraryQuery) -> Unit,
    select: (SpotifyLibrarySong) -> Unit,
    account: () -> Unit
) {
    val query = window.query
    val source = query.source
    val page = window.page
    val error = window.error
    if (source == Playlists) {
        item(key = "liked") {
            MenuTile(
                title = "已喜欢的歌曲",
                subtitle = "来自 Spotify",
                icon = Icons.Filled.Favorite,
                tone = TileTone.PRIMARY,
                onClick = { show(SpotifyLibraryQuery(LikedSongs)) },
                transformationSpec = spec
            )
        }
    } else {
        item(key = "playlists") {
            InfoBanner(
                title = (source as? SpotifyLibraryPlaylist)?.name ?: "已喜欢的歌曲",
                body = "点歌曲选择手表播放或遥控",
                tone = BannerTone.NEUTRAL,
                badge = "第 ${query.pageNumber} 页"
            )
        }
    }
    query.previous()?.let { previous ->
        item(key = "previous") {
            MenuTile(
                title = "上一页",
                subtitle = "第 ${previous.pageNumber} 页",
                icon = Icons.AutoMirrored.Filled.KeyboardArrowLeft,
                tone = TileTone.SUBTLE,
                onClick = { show(previous) },
                transformationSpec = spec
            )
        }
    }
    if (error != null) {
        item(key = "failure") {
            InfoBanner(
                title = "无法读取音乐库",
                body = error,
                tone = BannerTone.ERROR
            )
        }
        item(key = "account") {
            MenuTile(
                title = "账号 / 重新授权",
                subtitle = "登录或更新音乐库权限",
                icon = Icons.Filled.AccountCircle,
                tone = TileTone.PRIMARY,
                onClick = account,
                transformationSpec = spec
            )
        }
        item(key = "retry") {
            MenuTile(
                title = "重试",
                subtitle = "重新读取本页",
                icon = Icons.Filled.Refresh,
                tone = TileTone.SUBTLE,
                onClick = { show(query) },
                transformationSpec = spec
            )
        }
        return
    }
    if (page == null) {
        item(key = "loading") {
            InfoBanner(
                title = "正在加载…",
                body = "Spotify · 第 ${query.pageNumber} 页",
                tone = BannerTone.NEUTRAL
            )
        }
        return
    }
    if (page.entries.isEmpty()) {
        item(key = "empty") {
            val message = when {
                query.offset != 0 || page.next != null -> "本页暂无内容"
                source == Playlists -> "还没有歌单"
                source == LikedSongs -> "还没有喜欢的歌曲"
                else -> "歌单暂无曲目"
            }
            InfoBanner(
                title = message,
                body = "可稍后刷新",
                tone = BannerTone.NEUTRAL
            )
        }
    }
    page.entries.forEachIndexed { index, entry ->
        val position = query.offset + index + 1
        item(key = "slot-$position") {
            when (entry) {
                is SpotifyLibraryPlaylist -> MenuTile(
                    title = entry.name,
                    subtitle = entry.itemCount?.let { "$it 项 · 查看歌单" } ?: "查看歌单",
                    icon = Icons.AutoMirrored.Filled.QueueMusic,
                    tone = TileTone.DEFAULT,
                    onClick = { show(SpotifyLibraryQuery(entry)) },
                    transformationSpec = spec
                )
                is SpotifyLibrarySong -> {
                    val songSubtitle =
                        if (entry.playable) {
                            entry.artists.ifBlank { "Spotify" }
                        } else {
                            listOfNotNull(
                                entry.artists.takeIf(String::isNotBlank),
                                "暂不可播放"
                            ).joinToString(" · ")
                        }
                    MenuTile(
                        title = entry.name,
                        subtitle = songSubtitle,
                        icon = Icons.Filled.MusicNote,
                        tone = if (entry.playable) TileTone.DEFAULT else TileTone.SUBTLE,
                        onClick = { select(entry) },
                        transformationSpec = spec
                    )
                }
                null -> InfoBanner(
                    title = "第 $position 项不可用",
                    body = "已失效或不支持",
                    tone = BannerTone.NEUTRAL
                )
            }
        }
    }
    page.next?.let { next ->
        item(key = "next") {
            MenuTile(
                title = "下一页",
                subtitle = "第 ${next.pageNumber} 页",
                icon = Icons.AutoMirrored.Filled.KeyboardArrowRight,
                tone = TileTone.SUBTLE,
                onClick = { show(next) },
                transformationSpec = spec
            )
        }
    }
    item(key = "refresh") {
        val count = page.total?.let { " · 共 $it 项" }.orEmpty()
        MenuTile(
            title = "刷新本页",
            subtitle = "第 ${query.pageNumber} 页$count",
            icon = Icons.Filled.Refresh,
            tone = TileTone.SUBTLE,
            onClick = { show(query) },
            transformationSpec = spec
        )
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

@Composable
private fun SpotifyAttribution() {
    val path = remember { PathParser().parsePathString(SPOTIFY_ICON).toPath() }
    Canvas(Modifier.padding(end = 12.dp).size(26.dp, 25.dp)) {
        scale(size.width / 236.05f, pivot = Offset.Zero) { drawPath(path, Color.White) }
    }
}

// Spotify's white attribution icon (Primary_Logo_White_RGB.svg), unchanged geometry.
// https://developer.spotify.com/images/guidelines/design/2024-spotify-logo-icon.zip
private const val SPOTIFY_ICON =
    "M 122.37 3.31 C 61.99 0.91 11.1 47.91 8.71 108.29 c -2.4 60.38 44.61 111.26 104.98 113.66 60.38 " +
    "2.4 111.26 -44.6 113.66 -104.98 C 229.74 56.59 182.74 5.7 122.37 3.31 Z m 46.18 160.28 c -1.36 " +
    "2.4 -4.01 3.6 -6.59 3.24 -0.79 -0.11 -1.58 -0.37 -2.32 -0.79 -14.46 -8.23 -30.22 -13.59 -46.84 " +
    "-15.93 -16.62 -2.34 -33.25 -1.53 -49.42 2.4 -3.51 0.85 -7.04 -1.3 -7.89 -4.81 -0.85 -3.51 1.3 " +
    "-7.04 4.81 -7.89 17.78 -4.32 36.06 -5.21 54.32 -2.64 18.26 2.57 35.58 8.46 51.49 17.51 3.13 " +
    "1.79 4.23 5.77 2.45 8.91 Z m 14.38 -28.72 c -2.23 4.12 -7.39 5.66 -11.51 3.43 -16.92 -9.15 " +
    "-35.24 -15.16 -54.45 -17.86 -19.21 -2.7 -38.47 -1.97 -57.26 2.16 -1.02 0.22 -2.03 0.26 -3.01 0.12 " +
    "-3.41 -0.48 -6.33 -3.02 -7.11 -6.59 -1.01 -4.58 1.89 -9.11 6.47 -10.12 20.77 -4.57 42.06 -5.38 " +
    "63.28 -2.4 21.21 2.98 41.46 9.62 60.16 19.74 4.13 2.23 5.66 7.38 3.43 11.51 Z m 15.94 -32.38 c " +
    "-2.1 4.04 -6.47 6.13 -10.73 5.53 -1.15 -0.16 -2.28 -0.52 -3.37 -1.08 -19.7 -10.25 -40.92 -17.02 " +
    "-63.07 -20.13 -22.15 -3.11 -44.42 -2.45 -66.18 1.97 -5.66 1.15 -11.17 -2.51 -12.32 -8.16 -1.15 " +
    "-5.66 2.51 -11.17 8.16 -12.32 24.1 -4.89 48.74 -5.62 73.25 -2.18 24.51 3.44 47.99 10.94 69.81 " +
    "22.29 5.12 2.66 7.11 8.97 4.45 14.09 Z"

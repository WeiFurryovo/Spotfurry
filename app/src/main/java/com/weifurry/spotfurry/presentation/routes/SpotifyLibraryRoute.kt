package com.weifurry.spotfurry.presentation.routes

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.BackHandler
import com.weifurry.spotfurry.presentation.components.SpotifyAttribution
import com.weifurry.spotfurry.presentation.components.SpotifyCover
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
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
    developerMode: Boolean,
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
                        SpotifyAttribution(Modifier.padding(end = 12.dp))
                        Text(title)
                    }
                }
                if (song != null) {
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
                    if (developerMode && uri != null) {
                        item(key = "soloist") {
                            MenuTile(
                                title = "云端 Soloist 播放",
                                subtitle = "实验功能 · 需独立服务器",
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
                                subtitle = "实验功能 · 兼容性未确认",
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
                                subtitle = "实验功能 · 需设备支持",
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

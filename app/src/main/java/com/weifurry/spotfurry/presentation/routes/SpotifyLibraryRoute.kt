package com.weifurry.spotfurry.presentation.routes

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.collectAsState
import com.weifurry.spotfurry.data.spotify.SpotifyPlaybackClient
import com.weifurry.spotfurry.data.spotify.spotifyHint
import com.weifurry.spotfurry.playback.Access
import com.weifurry.spotfurry.playback.DeviceCheck
import com.weifurry.spotfurry.playback.RemoteDevice
import com.weifurry.spotfurry.playback.Readiness
import com.weifurry.spotfurry.playback.playbackAccess
import com.weifurry.spotfurry.playback.readiness
import com.weifurry.spotfurry.playback.watchPlayback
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
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Watch
import androidx.compose.material.icons.filled.Search
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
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
import com.weifurry.spotfurry.data.spotify.SpotifyLibrarySource.Search
import com.weifurry.spotfurry.presentation.theme.SpotfurryColors
import com.weifurry.spotfurry.data.spotify.SpotifySession
import com.weifurry.spotfurry.data.spotify.spotifyLibraryHint
import com.weifurry.spotfurry.presentation.components.BannerTone
import com.weifurry.spotfurry.presentation.components.InfoBanner
import com.weifurry.spotfurry.presentation.components.MenuTile
import com.weifurry.spotfurry.presentation.components.TileTone
import com.weifurry.spotfurry.watch.WatchAccess
import com.weifurry.spotfurry.watch.watchAccess
import com.weifurry.spotfurry.playback.WatchSource
import com.weifurry.spotfurry.widevine.spotifyWidevineAccess
import com.weifurry.spotfurry.widevine.SpotifyTrackCheck
import com.weifurry.spotfurry.diagnostics.WatchDrmProbe
import com.weifurry.spotfurry.diagnostics.WatchDrmReport
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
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
    var showRemote by mutableStateOf(false)
    var showWidevine by mutableStateOf(false)
    var drmReport by mutableStateOf<WatchDrmReport?>(null)
    var check by mutableStateOf<DeviceCheck>(DeviceCheck.Checking)
    var refresh by mutableStateOf(0)
}

@Composable
internal fun SpotifyLibraryRoute(
    session: SpotifySession,
    client: SpotifyLibraryClient,
    onBack: () -> Unit,
    onAccount: () -> Unit,
    playbackClient: SpotifyPlaybackClient,
    interactive: Boolean,
    onPlayWatch: (List<SpotifyLibrarySong>) -> Unit,
    onOpenWatch: () -> Unit,
    onPlayRemote: suspend (String, RemoteDevice, () -> Boolean) -> Unit
) {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val account by session.accountChanges.collectAsStateWithLifecycle()
    var root by remember(session, client, account) { mutableStateOf(LibraryWindow(SpotifyLibraryQuery())) }
    var detail by remember(session, client, account) { mutableStateOf<LibraryWindow?>(null) }
    var selected by remember(session, client, account) { mutableStateOf<SongSelection?>(null) }
    var leaving by remember(session, client) { mutableStateOf(false) }
    val window = detail ?: root
    val selection = selected
    val song = selection?.song
    val source = window.query.source

    fun current() = !leaving && account == session.accountGeneration() && window === (detail ?: root) && selection === selected &&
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
    val lifecycleState by lifecycle.currentStateFlow.collectAsState()
    val live by watchPlayback.active.collectAsStateWithLifecycle()
    val visible = interactive && lifecycleState.isAtLeast(Lifecycle.State.RESUMED)
    val access = remember(session, account, selection, selection?.refresh, visible) { session.playbackAccess() }
    val eligible = readiness(access, live != null, song?.remoteUri != null, DeviceCheck.Checking)
    LaunchedEffect(selection, selection?.refresh, selection?.showRemote, visible, eligible) {
        if (selection == null) return@LaunchedEffect
        selection.check = DeviceCheck.Checking
        if (!selection.showRemote || !visible || eligible != Readiness.CHECKING) return@LaunchedEffect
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
    val scroll = if (song == null) window.scroll else remember(song) { TransformingLazyColumnState() }
    val title = when {
        song != null -> "歌曲详情"
        source == Playlists -> "我的歌单"
        source == LikedSongs -> "已喜欢的歌曲"
        source is Search -> "搜索结果"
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
                    val check = selection.check
                    val device = (check as? DeviceCheck.Active)?.device
                    val status = readiness(access, live != null, uri != null, check)
                    val watch = session.watchAccess()
                    val queue = window.page?.entries.orEmpty().dropWhile { it !== song }
                        .filterIsInstance<SpotifyLibrarySong>().filter { it.playable }
                    val other = live != null && live?.source != WatchSource.SPOTIFY
                    if (uri != null && queue.isNotEmpty()) {
                        item(key = "watch") {
                            MenuTile(
                                title = "在手表播放",
                                subtitle = when {
                                    other -> "请先停止本机音频"
                                    watch != WatchAccess.GRANTED -> watch.label
                                    queue.size == 1 -> "Spotify Premium · 本机"
                                    else -> "从这首播到页尾 · ${queue.size} 首"
                                },
                                icon = Icons.Filled.Watch,
                                tone = TileTone.PRIMARY,
                                onClick = {
                                    if (current() && visible && !selection.sending) {
                                        if (other || watch != WatchAccess.GRANTED) onOpenWatch()
                                        else onPlayWatch(queue)
                                    }
                                },
                                transformationSpec = spec
                            )
                        }
                    }
                    item(key = "remote-toggle") {
                        MenuTile(
                            title = "遥控其他设备",
                            subtitle = if (selection.showRemote) "收起设备" else "手表不出声 · 查看设备",
                            icon = Icons.Filled.Cast,
                            onClick = {
                                if (current() && visible && !selection.sending) selection.showRemote = !selection.showRemote
                            },
                            transformationSpec = spec
                        )
                    }
                    if (selection.showRemote) item(key = "remote") {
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
                                                onPlayRemote(uri, device, ::current)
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
                    if (selection.showRemote && (status == Readiness.SIGN_IN || status == Readiness.AUTHORIZE)) {
                        item(key = "account") {
                            MenuTile(title = "账号与授权", icon = Icons.Filled.AccountCircle,
                                onClick = { leave(onAccount) }, transformationSpec = spec)
                        }
                    } else if (selection.showRemote && status !in setOf(Readiness.CHECKING, Readiness.UNAVAILABLE, Readiness.BUSY) && !selection.sending) {
                        item(key = "refresh-device") {
                            MenuTile(title = "重新检查设备", icon = Icons.Filled.Refresh,
                                onClick = { if (current()) selection.refresh++ }, transformationSpec = spec)
                        }
                    }
                    val localAccess = spotifyWidevineAccess(access != Access.SIGN_IN, song.playable)
                    item(key = "widevine-access") {
                        MenuTile(
                            title = "原生 Widevine 说明",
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
        item(key = "search") {
            var text by remember(window) { mutableStateOf("") }
            val focus = LocalFocusManager.current
            fun submit() {
                val term = text.trim().takeIf(String::isNotBlank) ?: return
                focus.clearFocus()
                show(SpotifyLibraryQuery(Search(term)))
            }
            Column(Modifier.fillMaxWidth()) {
                BasicTextField(
                    value = text,
                    onValueChange = { text = it.take(80).filterNot(Char::isISOControl) },
                    singleLine = true,
                    textStyle = TextStyle(fontSize = 14.sp, color = SpotfurryColors.TextPrimary),
                    cursorBrush = SolidColor(SpotfurryColors.EmeraldSoft),
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                    keyboardActions = KeyboardActions(onSearch = { submit() }),
                    modifier = Modifier.fillMaxWidth().background(SpotfurryColors.SurfaceCard, RoundedCornerShape(24.dp))
                        .padding(horizontal = 14.dp, vertical = 14.dp).semantics { contentDescription = "搜索歌曲或歌手" },
                    decorationBox = { field ->
                        Box {
                            if (text.isEmpty()) Text("搜索歌曲或歌手", fontSize = 13.sp, color = SpotfurryColors.TextSecondary)
                            field()
                        }
                    }
                )
                if (text.isNotBlank()) MenuTile("搜索歌曲", text.trim(), Icons.Filled.Search, TileTone.PRIMARY,
                    onClick = ::submit, transformationSpec = spec)
            }
        }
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
                title = (source as? SpotifyLibraryPlaylist)?.name ?: (source as? Search)?.term ?: "已喜欢的歌曲",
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
                source is Search -> "没有找到歌曲"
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

package com.weifurry.spotfurry.presentation.routes

import android.view.View
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AccountCircle
import androidx.compose.material.icons.filled.Album
import androidx.compose.material.icons.filled.Forward10
import androidx.compose.material.icons.filled.Headphones
import androidx.compose.material.icons.filled.LibraryMusic
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Replay10
import androidx.compose.material.icons.filled.SkipNext
import androidx.compose.material.icons.filled.SkipPrevious
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.Watch
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.wear.compose.foundation.lazy.TransformingLazyColumn
import androidx.wear.compose.foundation.lazy.rememberTransformingLazyColumnState
import androidx.wear.compose.material3.Button
import androidx.wear.compose.material3.EdgeButton
import androidx.wear.compose.material3.EdgeButtonSize
import androidx.wear.compose.material3.ListHeader
import androidx.wear.compose.material3.ScreenScaffold
import androidx.wear.compose.material3.Text
import androidx.wear.compose.material3.lazy.rememberTransformationSpec
import com.weifurry.spotfurry.audio.AudioOutputPolicy
import com.weifurry.spotfurry.data.spotify.SpotifyLibrarySong
import com.weifurry.spotfurry.data.spotify.SpotifySession
import com.weifurry.spotfurry.diagnostics.WatchDrmProbe
import com.weifurry.spotfurry.diagnostics.WatchDrmReport
import com.weifurry.spotfurry.playback.WatchSource
import com.weifurry.spotfurry.playback.watchPlayback
import com.weifurry.spotfurry.presentation.components.BannerTone
import com.weifurry.spotfurry.presentation.components.InfoBanner
import com.weifurry.spotfurry.presentation.components.LocalVolumePanel
import com.weifurry.spotfurry.presentation.components.MenuTile
import com.weifurry.spotfurry.presentation.components.PlayerAction
import com.weifurry.spotfurry.presentation.components.PlayerMenu
import com.weifurry.spotfurry.presentation.components.PlayerSurface
import com.weifurry.spotfurry.presentation.components.SpotifyAttribution
import com.weifurry.spotfurry.presentation.components.SpotifyCover
import com.weifurry.spotfurry.presentation.components.TileTone
import com.weifurry.spotfurry.presentation.components.playbackFraction
import com.weifurry.spotfurry.presentation.model.formatClock
import com.weifurry.spotfurry.presentation.theme.SpotfurryColors
import com.weifurry.spotfurry.watch.SpotifyWatchService
import com.weifurry.spotfurry.watch.WatchAccess
import com.weifurry.spotfurry.watch.WatchAction
import com.weifurry.spotfurry.watch.WatchStage
import com.weifurry.spotfurry.watch.WatchStatus
import com.weifurry.spotfurry.watch.watchAccess
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.mozilla.geckoview.GeckoView

@Composable
internal fun SpotifyWatchRoute(
    session: SpotifySession,
    interactive: Boolean,
    onBack: () -> Unit,
    onLibrary: () -> Unit,
    onSongs: () -> Unit,
    onAccount: () -> Unit,
    onDrm: () -> Unit,
    onPlay: (List<SpotifyLibrarySong>) -> Unit
) {
    val current by SpotifyWatchService.status.collectAsStateWithLifecycle()
    val account by session.accountChanges.collectAsStateWithLifecycle()
    val status = current?.takeIf { it.request.account == account }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val lifecycleState by lifecycle.currentStateFlow.collectAsStateWithLifecycle(minActiveState = Lifecycle.State.CREATED)
    val visible = interactive && lifecycleState == Lifecycle.State.RESUMED
    if (status == null || status.issue != null) {
        key(status?.request?.number, account) {
            WatchSetup(session, status, onBack, onSongs, onAccount, onDrm, onPlay)
        }
    } else if (status.transport) {
        WatchTransport(status, visible, onLibrary, onSongs, onPlay)
    } else {
        val number = status.request.number
        fun cancel() = SpotifyWatchService.control(number, WatchAction.STOP)
        BackHandler { cancel(); onBack() }
        val tab = if (status.showBrowser && visible) SpotifyWatchService.activationTab(number) else null
        if (tab != null && tab.isOpen) {
            key(tab) {
                AndroidView(
                    modifier = Modifier.fillMaxSize(),
                    factory = { context ->
                        GeckoView(context).apply {
                            isSaveEnabled = false
                            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
                            setViewBackend(GeckoView.BACKEND_TEXTURE_VIEW)
                            setSession(tab)
                        }
                    },
                    onRelease = { it.releaseSession() }
                )
            }
        } else {
            BoxWithConstraints(Modifier.fillMaxSize().background(SpotfurryColors.OledBlack), contentAlignment = Alignment.Center) {
                Column(Modifier.width(minOf(maxWidth, maxHeight) * .75f),
                    horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    SpotifyAttribution()
                    Text(status.stage.title, fontSize = 14.sp, textAlign = TextAlign.Center)
                    Text(status.song.name, fontSize = 12.sp, color = SpotfurryColors.TextSecondary,
                        maxLines = 1, overflow = TextOverflow.Ellipsis, textAlign = TextAlign.Center)
                    Button(onClick = ::cancel) { Text("取消") }
                }
            }
        }
    }
}

@Composable
private fun WatchSetup(
    session: SpotifySession,
    status: WatchStatus?,
    onBack: () -> Unit,
    onSongs: () -> Unit,
    onAccount: () -> Unit,
    onDrm: () -> Unit,
    onPlay: (List<SpotifyLibrarySong>) -> Unit
) {
    val context = LocalContext.current
    val access = session.watchAccess()
    val live by watchPlayback.active.collectAsStateWithLifecycle()
    val other = live?.takeIf { it.source != WatchSource.SPOTIFY }
    var hardware by remember { mutableStateOf<WatchDrmReport?>(null) }
    LaunchedEffect(live?.id) {
        if (live == null) hardware = withContext(Dispatchers.IO) { WatchDrmProbe.inspect() }
    }
    var headphones by remember { mutableStateOf(AudioOutputPolicy.isHeadphonesOnly(context)) }
    val list = rememberTransformingLazyColumnState()
    val spec = rememberTransformationSpec()
    val issue = status?.issue
    fun dismissIssue() {
        if (status != null) SpotifyWatchService.control(status.request.number, WatchAction.STOP)
    }
    ScreenScaffold(scrollState = list, edgeButton = {
        EdgeButton(onClick = { dismissIssue(); onBack() }, buttonSize = EdgeButtonSize.ExtraSmall) { Text("返回") }
    }) { padding ->
        TransformingLazyColumn(state = list, contentPadding = padding) {
            item { ListHeader { Text("手表播放") } }
            if (other != null) {
                item {
                    MenuTile("停止当前音频", other.source.label, Icons.Filled.Stop, TileTone.DANGER,
                        onClick = { watchPlayback.stop(other.id) }, transformationSpec = spec)
                }
            }
            if (issue != null) {
                item { InfoBanner("播放已停止", issue.detail, BannerTone.WARNING, issue.code) }
                if (other == null && access == WatchAccess.GRANTED) {
                    item {
                        MenuTile("重试", status.song.name, Icons.Filled.Refresh, TileTone.PRIMARY,
                            onClick = { onPlay(status.request.songs.dropWhile { it.id != status.song.id }) },
                            transformationSpec = spec)
                    }
                }
            }
            if (access == WatchAccess.GRANTED && other == null) {
                item {
                    MenuTile("选择歌曲", "搜索 · 歌单 · 已喜欢", Icons.Filled.LibraryMusic, TileTone.PRIMARY,
                        onClick = { dismissIssue(); onSongs() }, transformationSpec = spec)
                }
            }
            item {
                InfoBanner(access.label, access.detail,
                    if (access == WatchAccess.GRANTED) BannerTone.SUCCESS else BannerTone.WARNING)
            }
            if (access != WatchAccess.GRANTED || issue != null) {
                item {
                    MenuTile("账号与授权", "查看权限或扫码", Icons.Filled.AccountCircle,
                        onClick = { dismissIssue(); onAccount() }, transformationSpec = spec)
                }
            }
            if (other == null) item {
                MenuTile(if (headphones) "仅限耳机 · 开" else "仅限耳机 · 关",
                    if (headphones) "无耳机时禁止播放" else "允许手表扬声器", Icons.Filled.Headphones,
                    onClick = {
                        headphones = !headphones
                        AudioOutputPolicy.setHeadphonesOnly(context, headphones)
                    }, transformationSpec = spec)
            }
            item {
                InfoBanner("实验版 · Spotify", "手表用内置浏览器运行官方 Web Playback SDK。选歌后轻点开始，音频不经手机转发。部分手表不支持。")
            }
            if (other == null) item {
                val report = hardware
                InfoBanner("本机能力", report?.summary() ?: "正在读取系统信息…",
                    if (report?.widevineSupported == false) BannerTone.WARNING else BannerTone.NEUTRAL)
            }
            item {
                MenuTile("系统受保护媒体", "Widevine 诊断与预配", Icons.Filled.Lock, TileTone.SUBTLE,
                    onClick = onDrm, transformationSpec = spec)
            }
        }
    }
}

@Composable
private fun WatchTransport(
    status: WatchStatus,
    visible: Boolean,
    onLibrary: () -> Unit,
    onSongs: () -> Unit,
    onPlay: (List<SpotifyLibrarySong>) -> Unit
) {
    val number = status.request.number
    var showMore by remember(number) { mutableStateOf(false) }
    var volume by remember(number) { mutableStateOf(false) }
    val playing = status.stage == WatchStage.PLAYING
    fun command(action: WatchAction, position: Long = 0L) {
        if (visible) SpotifyWatchService.control(number, action, position)
    }
    val elapsed = formatClock((status.position / 1000).toInt())
    val total = formatClock((status.duration / 1000).toInt())
    PlayerSurface(
        title = status.song.name,
        subtitle = "手表 · ${status.song.artists.ifBlank { "Spotify" }}",
        header = PlayerAction(Icons.Filled.Watch, "音乐库", click = onLibrary),
        previous = PlayerAction(Icons.Filled.SkipPrevious, "上一首或重播", status.allows(WatchAction.PREVIOUS)) {
            command(WatchAction.PREVIOUS)
        },
        primary = PlayerAction(if (playing) Icons.Filled.Pause else Icons.Filled.PlayArrow,
            if (playing) "暂停" else "继续", status.allows(status.toggle)) { command(status.toggle) },
        next = PlayerAction(Icons.Filled.SkipNext, "下一首", status.allows(WatchAction.NEXT)) { command(WatchAction.NEXT) },
        shortcut = PlayerAction(Icons.Filled.Album, "封面与队列") { showMore = true },
        progress = playbackFraction(status.position, status.duration),
        timeLabel = "$elapsed / $total",
        onVolume = { volume = true },
        onMore = { showMore = true }
    )
    LocalVolumePanel(volume, visible) { volume = false }
    PlayerMenu(showMore, "手表播放", { showMore = false }) { spec ->
        item { SpotifyCover(status.song.coverUrl, status.song.webUrl) }
        item {
            val audio = when (status.mediaActive) {
                true -> "浏览器报告媒体正在播放"
                false -> "浏览器媒体未活动"
                null -> "浏览器媒体状态未报告"
            }
            InfoBanner(status.song.name, "${status.song.artists}\nSpotify · 本机 · ${status.stage.title}\n$elapsed / $total\n$audio")
        }
        item {
            MenuTile("停止播放", "断开手表播放端", Icons.Filled.Stop, TileTone.DANGER,
                onClick = { command(WatchAction.STOP) }, transformationSpec = spec)
        }
        item {
            MenuTile("重新选歌", icon = Icons.Filled.LibraryMusic, onClick = {
                showMore = false
                onSongs()
            }, transformationSpec = spec)
        }
        if (status.allows(WatchAction.SEEK)) {
            item { MenuTile("后退 10 秒", icon = Icons.Filled.Replay10,
                onClick = { command(WatchAction.SEEK, status.position - 10_000L) }, transformationSpec = spec) }
            item { MenuTile("前进 10 秒", icon = Icons.Filled.Forward10,
                onClick = { command(WatchAction.SEEK, status.position + 10_000L) }, transformationSpec = spec) }
        }
        val queue = status.request.songs
        item { InfoBanner("本次队列 · ${queue.size} 首", "来自选歌时的这一页") }
        queue.forEachIndexed { index, song ->
            item(key = "queue-$index") {
                MenuTile(song.name, song.artists, Icons.Filled.PlayArrow,
                    if (status.song.id == song.id) TileTone.PRIMARY else TileTone.DEFAULT,
                    onClick = { if (visible) onPlay(queue.drop(index)) }, transformationSpec = spec)
            }
        }
    }
}

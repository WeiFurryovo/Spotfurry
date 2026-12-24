package com.weifurry.spotfurry.presentation.routes

import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.QueueMusic
import androidx.compose.material.icons.filled.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.wear.compose.material3.Text
import com.weifurry.spotfurry.presentation.components.*
import com.weifurry.spotfurry.presentation.model.RepeatMode
import com.weifurry.spotfurry.presentation.player.RemoteCommandQueue.Tap
import com.weifurry.spotfurry.presentation.player.SpotfurryState
import com.weifurry.spotfurry.presentation.player.blockedBy
import com.weifurry.spotfurry.presentation.theme.SpotfurryColors

@Composable
internal fun NowPlayingRoute(
    state: SpotfurryState,
    onTogglePlayPause: () -> Unit,
    onSkipNext: () -> Unit,
    onSkipPrevious: () -> Unit,
    onToggleShuffle: () -> Unit,
    onCycleRepeat: () -> Unit,
    onExitDemo: () -> Unit,
    onVolumeChange: (Int) -> Unit,
    onOpenQueue: () -> Unit,
    onOpenLibrary: () -> Unit
) {
    val track = state.currentTrack
    if (state.isSpotifyNotice || state.queue.isEmpty()) {
        if (state.queue.isEmpty()) PlayerNotice("Spotfurry", "打开音乐库，选择播放来源", onOpenLibrary)
        else PlayerNotice(track.title, track.artist, onOpenLibrary)
        return
    }
    val remote = state.isSpotifyPlayback
    val source = if (!remote) "演示" else if (state.controlAllowed) "遥控" else "只读"
    var showMore by remember(remote) { mutableStateOf(false) }
    var showVolume by remember(remote) { mutableStateOf(false) }
    val playing = state.isPlaying
    val library = PlayerAction(Icons.Filled.LibraryMusic, "音乐库", click = onOpenLibrary)
    val artwork = PlayerAction(Icons.Filled.Album, "专辑封面与详情") { showMore = true }
    val queue = PlayerAction(Icons.AutoMirrored.Filled.QueueMusic, "播放队列", click = onOpenQueue)
    PlayerSurface(
        title = track.title,
        subtitle = "$source · ${track.artist}",
        header = library,
        previous = PlayerAction(Icons.Filled.SkipPrevious, "上一首", !Tap.Previous.blockedBy(state), onSkipPrevious),
        primary = PlayerAction(if (playing) Icons.Filled.Pause else Icons.Filled.PlayArrow,
            if (playing) "暂停" else "播放", !Tap.PlayPause.blockedBy(state), onTogglePlayPause),
        next = PlayerAction(Icons.Filled.SkipNext, "下一首", !Tap.Next.blockedBy(state), onSkipNext),
        shortcut = if (remote && track.coverUrl != null) artwork else if (remote) library else queue,
        progress = state.progress.takeIf { state.hasProgress },
        timeLabel = "$source · ${state.timeRangeLabel}",
        onVolume = if (state.volumePercent != null) ({ showVolume = true }) else null,
        onMore = { showMore = true }
    )
    VolumePanel(showVolume, if (state.volumePercent == null) "音量不可调" else "${source}音量",
        state.volumePercent, { showVolume = false }) { onVolumeChange(it * 5) }
    PlayerMenu(showMore, "播放选项", { showMore = false }) { spec ->
        if (remote && !state.controlAllowed) {
            item(key = "read-only") {
                InfoBanner("仅显示播放状态", "请确认遥控权限，并在 Spotify 中选择可控设备。", BannerTone.WARNING)
            }
        }
        if (remote && track.webUrl != null) {
            item(key = "cover") { SpotifyCover(track.coverUrl, track.webUrl) }
        }
        item(key = "details") {
            InfoBanner(title = track.title, body = "${track.artist}\n${state.playbackSummary}")
        }
        item(key = "library") {
            MenuTile(title = "音乐库", icon = library.icon, onClick = {
                showMore = false
                onOpenLibrary()
            }, transformationSpec = spec)
        }
        item(key = "queue") {
            MenuTile(title = if (remote) "当前遥控曲目" else "播放队列 · ${state.queue.size} 首",
                icon = queue.icon, onClick = {
                    showMore = false
                    onOpenQueue()
                }, transformationSpec = spec)
        }
        if (!remote) {
            item(key = "exit-demo") {
                MenuTile(title = "退出演示", icon = Icons.Filled.Close, onClick = {
                    showMore = false
                    onExitDemo()
                }, transformationSpec = spec)
            }
            item(key = "like") {
                MenuTile(title = if (state.isLiked) "已喜欢" else "喜欢这首歌", subtitle = "仅限演示歌曲",
                    icon = if (state.isLiked) Icons.Filled.Favorite else Icons.Filled.FavoriteBorder,
                    tone = if (state.isLiked) TileTone.PRIMARY else TileTone.DEFAULT,
                    onClick = state::toggleLike, transformationSpec = spec)
            }
        }
        if (!Tap.Shuffle.blockedBy(state)) {
            item(key = "shuffle") {
                MenuTile(title = if (state.shuffleEnabled) "随机播放已开" else "随机播放已关",
                    icon = Icons.Filled.Shuffle, tone = if (state.shuffleEnabled) TileTone.PRIMARY else TileTone.DEFAULT,
                    onClick = onToggleShuffle, transformationSpec = spec)
            }
        }
        if (!Tap.Repeat.blockedBy(state)) {
            item(key = "repeat") {
                MenuTile(title = if (state.repeatMode == RepeatMode.Off) "循环已关" else state.repeatMode.label,
                    icon = if (state.repeatMode == RepeatMode.Track) Icons.Filled.RepeatOne else Icons.Filled.Repeat,
                    tone = if (state.repeatMode == RepeatMode.Off) TileTone.DEFAULT else TileTone.PRIMARY,
                    onClick = onCycleRepeat, transformationSpec = spec)
            }
        }
    }
}

@Composable
internal fun RetiredSourceRoute(onOpenLibrary: () -> Unit) {
    PlayerNotice("播放源已停用", "原有点播已取消，返回音乐库重新选择。", onOpenLibrary)
}

@Composable
private fun PlayerNotice(title: String, detail: String, onOpenLibrary: () -> Unit) {
    BoxWithConstraints(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        val diameter = minOf(maxWidth, maxHeight, 280.dp)
        Column(Modifier.width(diameter * .78f), horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(title, fontWeight = FontWeight.SemiBold, fontSize = 15.sp, lineHeight = 18.sp,
                maxLines = 2, textAlign = TextAlign.Center, overflow = TextOverflow.Ellipsis)
            Text(detail, color = SpotfurryColors.TextSecondary, fontSize = 12.sp, lineHeight = 15.sp,
                maxLines = 3, textAlign = TextAlign.Center, overflow = TextOverflow.Ellipsis)
            PlayerKey(PlayerAction(Icons.Filled.LibraryMusic, "打开音乐库", click = onOpenLibrary),
                Modifier.width(80.dp).height(48.dp), 62f, 40f, 23f, main = true)
        }
    }
}

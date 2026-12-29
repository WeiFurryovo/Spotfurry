@file:OptIn(com.google.android.horologist.annotations.ExperimentalHorologistApi::class)

package com.weifurry.spotfurry.presentation.routes

import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.QueueMusic
import androidx.compose.material.icons.filled.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.google.android.horologist.media.ui.material3.components.controls.MediaButton
import com.google.android.horologist.media.ui.material3.components.display.MessageMediaDisplay
import com.google.android.horologist.media.ui.material3.screens.entity.DefaultEntityScreenHeader
import com.google.android.horologist.media.ui.material3.screens.entity.EntityScreen
import com.weifurry.spotfurry.presentation.components.*
import com.weifurry.spotfurry.presentation.model.RepeatMode
import com.weifurry.spotfurry.presentation.player.RemoteCommandQueue.Tap
import com.weifurry.spotfurry.presentation.player.SpotfurryState
import com.weifurry.spotfurry.presentation.player.blockedBy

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
    onBrowse: () -> Unit,
    onOpenLibrary: () -> Unit,
    onSettings: () -> Unit
) {
    val track = state.currentTrack
    val browse = PlayerAction(Icons.Filled.Home, "浏览音乐", click = onBrowse)
    val library = PlayerAction(Icons.Filled.LibraryMusic, "音乐库", click = onOpenLibrary)
    if (state.isSpotifyNotice || state.queue.isEmpty()) {
        // Keep the actual transport on screen while idle. Selecting music is not a play command.
        val detail = if (state.queue.isEmpty()) "点播放按钮选歌" else track.artist
        PlayerSurface(
            title = track.title, subtitle = detail, header = browse,
            previous = PlayerAction(Icons.Filled.SkipPrevious, "上一首", enabled = false) {},
            primary = PlayerAction(Icons.Filled.PlayArrow, "浏览并选择歌曲", click = onBrowse),
            next = PlayerAction(Icons.Filled.SkipNext, "下一首", enabled = false) {},
            trackControls = true, playing = null, progress = null, durationMs = 0L,
            timeLabel = detail, shortcut = library, onVolume = null,
            endAction = PlayerAction(Icons.Filled.Settings, "设置", click = onSettings)
        )
        return
    }
    val remote = state.isSpotifyPlayback
    val source = if (!remote) "演示" else if (state.controlAllowed) "遥控" else "只读"
    var showMore by remember(remote) { mutableStateOf(false) }
    var showVolume by remember(remote) { mutableStateOf(false) }
    val playing = state.isPlaying
    val queue = PlayerAction(Icons.AutoMirrored.Filled.QueueMusic, "播放队列", click = onOpenQueue)
    PlayerSurface(
        title = track.title,
        subtitle = if (remote && state.controlAllowed) track.artist else "$source · ${track.artist}",
        trackControls = true,
        playing = playing,
        durationMs = track.durationSeconds * 1_000L,
        coverUrl = track.coverUrl.takeIf { remote && track.webUrl != null },
        header = browse,
        previous = PlayerAction(Icons.Filled.SkipPrevious, "上一首", !Tap.Previous.blockedBy(state), onSkipPrevious),
        primary = PlayerAction(if (playing) Icons.Filled.Pause else Icons.Filled.PlayArrow,
            if (playing) "暂停" else "播放", !Tap.PlayPause.blockedBy(state), onTogglePlayPause),
        next = PlayerAction(Icons.Filled.SkipNext, "下一首", !Tap.Next.blockedBy(state), onSkipNext),
        shortcut = queue,
        progress = state.progress.takeIf { state.hasProgress },
        timeLabel = "$source · ${state.timeRangeLabel}",
        onVolume = if (state.volumePercent != null) ({ showVolume = true }) else null,
        endAction = PlayerAction(Icons.Filled.MoreHoriz, "更多操作") { showMore = true }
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
        item(key = "browse") {
            MenuTile(title = browse.label, icon = browse.icon, onClick = {
                showMore = false
                onBrowse()
            }, transformationSpec = spec)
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
    EntityScreen(
        headerContent = { DefaultEntityScreenHeader(title) },
        buttonsContent = { MessageMediaDisplay(message = detail) },
        content = {
            item { MediaButton(onOpenLibrary, Icons.Filled.LibraryMusic, "打开音乐库", Modifier.size(48.dp)) }
        }
    )
}

@file:OptIn(com.google.android.horologist.annotations.ExperimentalHorologistApi::class)

package com.weifurry.spotfurry.presentation.routes

import android.widget.Toast
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.QueueMusic
import androidx.compose.material.icons.filled.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.unit.dp
import androidx.wear.compose.material3.Dialog
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.material3.ScreenScaffold
import com.google.android.horologist.compose.layout.ScalingLazyColumn
import com.google.android.horologist.compose.material.Chip
import com.google.android.horologist.images.base.paintable.BitmapPaintable.Companion.asPaintable
import com.google.android.horologist.images.base.paintable.ImageVectorPaintable.Companion.asPaintable
import com.google.android.horologist.media.ui.material3.components.MediaArtwork
import com.google.android.horologist.media.ui.material3.components.background.ArtworkImageBackground
import com.google.android.horologist.media.ui.material3.components.controls.MediaButton
import com.google.android.horologist.media.ui.material3.components.display.MessageMediaDisplay
import com.google.android.horologist.media.ui.material3.screens.entity.DefaultEntityScreenHeader
import com.google.android.horologist.media.ui.material3.screens.entity.EntityScreen
import com.weifurry.spotfurry.connect.ConnectDevice
import com.weifurry.spotfurry.presentation.components.*
import com.weifurry.spotfurry.presentation.model.Track
import com.weifurry.spotfurry.presentation.player.RemoteCommandQueue.Tap
import com.weifurry.spotfurry.presentation.player.SpotfurryState
import com.weifurry.spotfurry.presentation.player.blockedBy

/** The idle triangle opens the same picker as a swipe, never an implicit playback target. */
internal fun SpotfurryState.primaryAction(onBrowse: () -> Unit, onToggle: () -> Unit): PlayerAction = when {
    isSpotifyNotice || queue.isEmpty() -> PlayerAction(Icons.Filled.PlayArrow, "浏览并选择歌曲", click = onBrowse)
    else -> PlayerAction(
        if (isPlaying) Icons.Filled.Pause else Icons.Filled.PlayArrow,
        if (isPlaying) "暂停" else "播放", !Tap.PlayPause.blockedBy(this), click = onToggle
    )
}

@Composable
internal fun NowPlayingRoute(
    state: SpotfurryState,
    onTogglePlayPause: () -> Unit,
    onSkipNext: () -> Unit,
    onSkipPrevious: () -> Unit,
    onExit: () -> Unit,
    onOpenRemote: () -> Unit,
    onVolumeChange: (Int) -> Unit,
    onOpenQueue: () -> Unit,
    onBrowse: () -> Unit,
    onOpenLibrary: () -> Unit,
    active: Boolean,
    saves: SaveActions?,
    connectDevices: List<ConnectDevice>? = null,
    connectStatus: String? = null
) {
    val track = state.currentTrack
    val remote = state.isSpotifyPlayback
    val devices = connectDevices.takeIf { remote }
    val current = devices?.singleOrNull { it.active }
    val connectTitle = when {
        devices == null -> null // Web remote or preview; not a Desktop response with zero devices.
        devices.isEmpty() -> "暂无在线设备"
        else -> current?.connectDisplayName ?: "暂无活跃设备"
    }
    val exitRemote = PlayerAction(Icons.Filled.Close, "退出遥控", enabled = active, click = onExit)
    val queue = PlayerAction(Icons.AutoMirrored.Filled.QueueMusic, "播放队列", click = onOpenQueue)
    if (state.isSpotifyNotice || state.queue.isEmpty()) {
        // Keep the same bottom row. An unavailable Connect device never falls back to local volume.
        var showOutput by remember(remote) { mutableStateOf(false) }
        val browse = PlayerAction(Icons.Filled.Home, "浏览音乐", click = onBrowse)
        val detail = if (state.queue.isEmpty()) "点播放或上滑选歌" else track.artist
        PlayerSurface(
            title = if (state.queue.isEmpty()) "选些内容来播放" else track.title,
            subtitle = detail, header = browse,
            previous = PlayerAction(Icons.Filled.SkipPrevious, "上一首", enabled = false) {},
            primary = state.primaryAction(onBrowse, onTogglePlayPause),
            next = PlayerAction(Icons.Filled.SkipNext, "下一首", enabled = false) {},
            trackControls = true, playing = false, progress = null, durationMs = 0L,
            timeLabel = detail, shortcut = queue, onVolume = { showOutput = true },
            watchOutput = !remote, songMenuEnabled = false,
            endAction = if (remote) exitRemote else
                PlayerAction(Icons.Filled.AddCircleOutline, "暂无可收藏曲目", enabled = false) {}
        )
        if (remote) {
            VolumePanel(
                showOutput, connectTitle ?: "暂无可控制的设备", null, { showOutput = false },
                remote = true, sourceAction = exitRemote,
                connectDevices = devices, connectStatus = connectStatus, onStep = {}
            )
        } else {
            val connect = PlayerAction(Icons.Filled.Devices, "Spotify 遥控", enabled = active) {
                showOutput = false
                onOpenRemote()
            }
            LocalVolumePanel(showOutput, active, sourceAction = connect) { showOutput = false }
        }
        return
    }
    val source = if (!remote) "演示" else if (state.controlAllowed) "遥控" else "只读"
    var showMore by remember(state.spotifyGeneration, track.id) { mutableStateOf(false) }
    val target = state.remoteTarget?.id
    var showVolume by remember(remote, target) { mutableStateOf(false) }
    val menu = PlayerAction(Icons.Filled.MoreVert, "歌曲操作") { showMore = true }
    val action = when {
        remote -> saves?.button ?: menu
        state.isLiked -> PlayerAction(Icons.Filled.CheckCircle, "已喜欢 · 演示", accent = true, click = menu.click)
        else -> PlayerAction(Icons.Filled.AddCircleOutline, "喜欢 · 仅限演示", click = state::toggleLike)
    }
    PlayerSurface(
        title = track.title,
        subtitle = if (remote && state.controlAllowed) track.artist else "$source · ${track.artist}",
        trackControls = true,
        playing = state.isPlaying,
        durationMs = track.durationSeconds * 1_000L,
        coverUrl = track.coverUrl.takeIf { remote && track.webUrl != null },
        header = menu,
        previous = PlayerAction(Icons.Filled.SkipPrevious, "上一首", !Tap.Previous.blockedBy(state), click = onSkipPrevious),
        primary = state.primaryAction(onBrowse, onTogglePlayPause),
        next = PlayerAction(Icons.Filled.SkipNext, "下一首", !Tap.Next.blockedBy(state), click = onSkipNext),
        shortcut = queue,
        progress = state.progress.takeIf { state.hasProgress },
        timeLabel = "$source · ${state.timeRangeLabel}",
        onVolume = { showVolume = true }, endAction = action
    )
    // A refreshed device list must never redirect a volume tap to a different player.
    val volumeAvailable = when {
        !remote -> true
        !state.controlAllowed || target.isNullOrBlank() -> false
        devices == null -> true
        else -> current?.controllable == true && current.id == target
    }
    VolumePanel(
        showVolume, if (remote) connectTitle ?: state.remoteDeviceName ?: "播放设备" else "演示设备",
        state.volumePercent.takeIf { volumeAvailable }, { showVolume = false }, remote = remote,
        sourceAction = exitRemote.takeIf { remote }, connectDevices = devices, connectStatus = connectStatus
    ) {
        if (remote == state.isSpotifyPlayback && target == state.remoteTarget?.id) onVolumeChange(it * 5)
    }
    Dialog(showMore, { showMore = false }) {
        SongMenu(track, state, saves, onOpenQueue, onBrowse, onOpenLibrary, onExit) { showMore = false }
    }
}

@Composable
private fun SongMenu(
    track: Track, state: SpotfurryState, saves: SaveActions?, onOpenQueue: () -> Unit,
    onBrowse: () -> Unit, onOpenLibrary: () -> Unit, onExit: () -> Unit, dismiss: () -> Unit
) {
    val uri = LocalUriHandler.current
    val context = LocalContext.current
    val cover = rememberSpotifyArtwork(track.coverUrl)
    val column = rememberBrowseColumn()
    val colors = browseColors()
    fun go(action: () -> Unit) {
        dismiss()
        action()
    }
    // Links come only from validated catalog IDs, not response-supplied URLs.
    fun open(url: String) {
        try {
            uri.openUri(url)
        } catch (_: RuntimeException) {
            Toast.makeText(context, "无法打开 Spotify 页面", Toast.LENGTH_SHORT).show()
        }
    }
    Box(Modifier.fillMaxSize()) {
        if (cover != null) ArtworkImageBackground(
            artwork = remember(cover) { cover.asPaintable() },
            colorScheme = MaterialTheme.colorScheme.copy(
                background = Color.Black, primaryContainer = Color.Transparent, onPrimary = Color.Black
            )
        )
        ScreenScaffold(scrollState = column.state, timeText = {}) {
            ScalingLazyColumn(column) {
                item(key = "artwork") {
                    if (cover != null) MediaArtwork(cover.asPaintable(), track.title, Modifier.size(58.dp))
                    else DefaultEntityScreenHeader("歌曲操作")
                }
                track.webUrl?.let { url -> item(key = "track") {
                    Chip("前往歌曲", { open(url) }, secondaryLabel = track.title,
                        icon = Icons.Filled.MusicNote.asPaintable(), colors = colors)
                } }
                if (saves != null) item(key = "save") {
                    Chip("加入歌单", { go(saves.openLocations) }, icon = Icons.Filled.AddCircleOutline.asPaintable(), colors = colors)
                }
                track.albumUrl?.let { url -> item(key = "album") {
                    Chip("前往专辑", { open(url) }, icon = Icons.Filled.Album.asPaintable(), colors = colors)
                } }
                track.artistUrl?.let { url -> item(key = "artist") {
                    Chip("前往艺人", { open(url) }, icon = Icons.Filled.Person.asPaintable(), colors = colors)
                } }
                if (!state.isSpotifyPlayback) item(key = "demo-like") {
                    Chip(if (state.isLiked) "取消喜欢" else "喜欢这首歌", state::toggleLike,
                        secondaryLabel = "仅限演示", icon = Icons.Filled.Favorite.asPaintable(), colors = browseColors(state.isLiked))
                }
                item(key = "queue") {
                    Chip("播放队列", { go(onOpenQueue) }, icon = Icons.AutoMirrored.Filled.QueueMusic.asPaintable(), colors = colors)
                }
                item(key = "browse") { Chip("浏览音乐", { go(onBrowse) }, icon = Icons.Filled.Home.asPaintable(), colors = colors) }
                item(key = "library") { Chip("音乐库", { go(onOpenLibrary) }, icon = Icons.Filled.LibraryMusic.asPaintable(), colors = colors) }
                item(key = "exit") {
                    Chip(if (state.isSpotifyPlayback) "退出遥控" else "退出演示", { go(onExit) },
                        icon = Icons.Filled.Close.asPaintable(), colors = colors)
                }
                item(key = "details") { MessageMediaDisplay(message = state.playbackSummary) }
                if (track.webUrl != null) item(key = "attribution") { SpotifyAttribution() }
            }
        }
    }
}

@Composable
internal fun RetiredSourceRoute(onOpenLibrary: () -> Unit) {
    EntityScreen(
        headerContent = { DefaultEntityScreenHeader("播放源已停用") },
        buttonsContent = { MessageMediaDisplay(message = "原有点播已取消，返回音乐库重新选择。") },
        content = {
            item { MediaButton(onOpenLibrary, Icons.Filled.LibraryMusic, "打开音乐库", Modifier.size(48.dp)) }
        }
    )
}

package com.weifurry.spotfurry.presentation.routes

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.GraphicEq
import androidx.compose.material.icons.filled.LibraryMusic
import androidx.compose.material.icons.filled.OpenInFull
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.Stop
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import com.weifurry.spotfurry.audio.formatMillisClock
import com.weifurry.spotfurry.playback.ActivePlayback
import com.weifurry.spotfurry.playback.WatchPhase
import com.weifurry.spotfurry.playback.WatchSource
import com.weifurry.spotfurry.playback.watchPlayback
import com.weifurry.spotfurry.presentation.components.InfoBanner
import com.weifurry.spotfurry.presentation.components.LocalVolumePanel
import com.weifurry.spotfurry.presentation.components.MenuTile
import com.weifurry.spotfurry.presentation.components.PlayerAction
import com.weifurry.spotfurry.presentation.components.PlayerMenu
import com.weifurry.spotfurry.presentation.components.PlayerSurface
import com.weifurry.spotfurry.presentation.components.playbackFraction

/** Reuse the trial's existing controller. Other sources expose only controls valid for the live session. */
@Composable
internal fun WatchSessionRoute(
    playback: ActivePlayback,
    interactive: Boolean,
    onOpenLibrary: () -> Unit,
    onDetails: (WatchSource) -> Unit
) {
    if (playback.source == WatchSource.SAMPLE) {
        LocalAudioRoute(onBack = onOpenLibrary, interactive = interactive, fromHome = true)
        return
    }
    var more by remember(playback.id) { mutableStateOf(false) }
    var volume by remember(playback.id) { mutableStateOf(false) }
    val track = playback.track
    val open = PlayerAction(Icons.Filled.OpenInFull, "会话详情") {
        if (watchPlayback.active.value?.id == playback.id) onDetails(playback.source)
    }
    val library = PlayerAction(Icons.Filled.LibraryMusic, "音乐库", click = onOpenLibrary)
    val position = formatMillisClock(track.positionMs)
    val duration = if (track.durationMs > 0L) formatMillisClock(track.durationMs) else "--:--"
    val info = "${playback.source.label} · ${track.phase.label}"
    PlayerSurface(
        title = track.title.ifBlank { playback.source.label },
        subtitle = info,
        header = library,
        previous = PlayerAction(Icons.Filled.Stop, "停止当前会话") { watchPlayback.stop(playback.id) },
        primary = when (track.phase) {
            WatchPhase.PLAYING -> PlayerAction(Icons.Filled.Pause, "暂停") { watchPlayback.pause(playback.id) }
            else -> open
        },
        next = if (track.phase == WatchPhase.PLAYING) open else library,
        shortcut = PlayerAction(Icons.Filled.GraphicEq, "会话信息") { more = true },
        progress = playbackFraction(track.positionMs, track.durationMs),
        timeLabel = "$info · $position / $duration",
        onVolume = { volume = true },
        onMore = { more = true }
    )
    LocalVolumePanel(volume, interactive) { volume = false }
    PlayerMenu(more, "当前会话", { more = false }) { spec ->
        item(key = "track") {
            InfoBanner(title = track.title.ifBlank { playback.source.label },
                body = listOf(track.artist, info, "$position / $duration").filter { it.isNotBlank() }.joinToString("\n"))
        }
        item(key = "details") {
            MenuTile(title = open.label, icon = open.icon, onClick = { more = false; open.click() }, transformationSpec = spec)
        }
        item(key = "library") {
            MenuTile(title = library.label, icon = library.icon, onClick = { more = false; onOpenLibrary() }, transformationSpec = spec)
        }
    }
}

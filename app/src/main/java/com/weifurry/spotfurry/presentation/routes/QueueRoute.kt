@file:OptIn(com.google.android.horologist.annotations.ExperimentalHorologistApi::class)

package com.weifurry.spotfurry.presentation.routes

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Album
import androidx.compose.material.icons.filled.Repeat
import androidx.compose.material.icons.filled.RepeatOne
import androidx.compose.material.icons.filled.Shuffle
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.wear.compose.material.ChipDefaults
import androidx.wear.compose.material3.IconButtonColors
import androidx.wear.compose.material3.IconButtonDefaults
import androidx.wear.compose.material3.ScreenScaffold
import androidx.wear.compose.material3.Text
import com.google.android.horologist.compose.layout.ScalingLazyColumn
import com.google.android.horologist.compose.layout.rememberResponsiveColumnState
import com.google.android.horologist.compose.material.Chip
import com.google.android.horologist.compose.material.Icon
import com.google.android.horologist.images.base.paintable.BitmapPaintable.Companion.asPaintable
import com.google.android.horologist.images.base.paintable.ImageVectorPaintable.Companion.asPaintable
import com.google.android.horologist.media.ui.material3.components.MediaArtwork
import com.google.android.horologist.media.ui.material3.components.controls.MediaButton
import com.google.android.horologist.media.ui.material3.components.controls.SeekToNextButton
import com.google.android.horologist.media.ui.material3.components.display.MessageMediaDisplay
import com.google.android.horologist.media.ui.material3.screens.entity.DefaultEntityScreenHeader
import com.weifurry.spotfurry.data.spotify.SpotifyLibrarySong
import com.weifurry.spotfurry.playback.WatchQueueView
import com.weifurry.spotfurry.presentation.components.rememberSpotifyArtwork
import com.weifurry.spotfurry.presentation.model.RepeatMode
import com.weifurry.spotfurry.presentation.model.Track
import com.weifurry.spotfurry.presentation.player.SpotfurryState
import com.weifurry.spotfurry.presentation.theme.SpotfurryColors

@Composable
internal fun QueueRoute(
    state: SpotfurryState,
    onSkipNext: () -> Unit,
    onSelectTrack: (Track) -> Unit,
    onToggleShuffle: () -> Unit,
    onCycleRepeat: () -> Unit,
    upcoming: List<SpotifyLibrarySong>?,
    queueMessage: String?,
    localTitle: String?,
    localArtist: String?,
    localCover: String?,
    watchQueue: WatchQueueView? = null,
    onSelectLocal: (Int) -> Unit = {}
) {
    val page = state.queuePresentation(upcoming, queueMessage, localTitle, localArtist, localCover, watchQueue)
    val column = key(page.source, watchQueue?.session) {
        rememberResponsiveColumnState(
            contentPadding = { PaddingValues(start = 3.dp, end = 3.dp, top = 6.dp, bottom = 52.dp) },
            verticalArrangement = Arrangement.spacedBy(2.dp)
        )
    }
    ScreenScaffold(scrollState = column.state, timeText = {}) {
        ScalingLazyColumn(column, Modifier.background(SpotfurryColors.OledBlack)) {
            item(key = "header") { DefaultEntityScreenHeader(if (watchQueue != null) "本机队列" else "队列") }
            page.source?.let { source ->
                item(key = "source") { QueueCaption(source) }
            }
            page.controls?.let { controls ->
                item(key = "controls") {
                    key(state.spotifyGeneration, state.remoteControlKey) {
                        QueueButtons(controls, onToggleShuffle, onCycleRepeat, onSkipNext)
                    }
                }
            }
            // Keep switch feedback near the buttons even with a long list of upcoming tracks.
            if (watchQueue != null && page.message != null) {
                item(key = "status") { QueueCaption(page.message, maxLines = 2) }
            }
            page.songs.forEachIndexed { index, song ->
                val rowKey = song.localSlot?.let { "watch-$it" } ?: "slot-$index"
                item(key = rowKey) { QueueSongRow(song, onSelectTrack, onSelectLocal) }
            }
            if (watchQueue == null && page.message != null) {
                item(key = "status") { MessageMediaDisplay(Modifier.padding(vertical = 12.dp), page.message) }
            }
        }
    }
}

@Composable
private fun QueueCaption(text: String, maxLines: Int = 1) {
    Text(
        text, modifier = Modifier.fillMaxWidth(.78f), color = SpotfurryColors.TextSecondary,
        fontSize = 12.sp, textAlign = TextAlign.Center, maxLines = maxLines, overflow = TextOverflow.Ellipsis
    )
}

@Composable
private fun QueueButtons(
    controls: QueueControls,
    onToggleShuffle: () -> Unit,
    onCycleRepeat: () -> Unit,
    onSkipNext: () -> Unit
) {
    val button = Modifier.size(48.dp)
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
        MediaButton(
            onClick = onToggleShuffle, icon = Icons.Filled.Shuffle,
            contentDescription = if (controls.shuffle) "随机播放已开启" else "随机播放已关闭",
            modifier = button, iconSize = 26.dp, enabled = controls.canShuffle,
            colors = queueButtonColors(controls.shuffle)
        )
        MediaButton(
            onClick = onCycleRepeat,
            icon = if (controls.repeat == RepeatMode.Track) Icons.Filled.RepeatOne else Icons.Filled.Repeat,
            contentDescription = "循环模式：${controls.repeat.label}",
            modifier = button, iconSize = 26.dp, enabled = controls.canRepeat,
            colors = queueButtonColors(controls.repeat != RepeatMode.Off)
        )
        SeekToNextButton(
            onClick = onSkipNext, contentDescription = "下一首", modifier = button,
            iconSize = 26.dp, enabled = controls.canSkip, colors = queueButtonColors(false)
        )
    }
}

@Composable
private fun queueButtonColors(active: Boolean): IconButtonColors {
    val tint = if (active) SpotfurryColors.Emerald else Color.White
    return IconButtonDefaults.filledIconButtonColors(
        containerColor = Color.Transparent, contentColor = tint,
        disabledContainerColor = Color.Transparent, disabledContentColor = tint.copy(alpha = .45f)
    )
}

@Composable
private fun QueueSongRow(song: QueueSong, onSelectTrack: (Track) -> Unit, onSelectLocal: (Int) -> Unit) {
    val title = song.title.ifBlank { "未知曲目" }
    val artist = song.artist?.takeIf { it.isNotBlank() }
    val color = if (song.current) SpotfurryColors.Emerald else Color.White
    val selectable = song.demo != null || song.selectableSlot != null
    // Keep read-only songs legible and expose them as text, not a disabled play action.
    val row = if (!selectable) Modifier.clearAndSetSemantics {
        contentDescription = listOfNotNull(title, artist).joinToString("，")
        if (song.current) stateDescription = "当前曲目"
    } else Modifier.semantics { selected = song.current }
    Chip(
        label = title, secondaryLabel = artist, modifier = row, largeIcon = true,
        enabled = selectable, onClick = {
            song.selectableSlot?.let(onSelectLocal) ?: song.demo?.let(onSelectTrack)
        },
        colors = ChipDefaults.chipColors(
            backgroundColor = Color.Transparent, disabledBackgroundColor = Color.Transparent,
            contentColor = color, disabledContentColor = color,
            secondaryContentColor = SpotfurryColors.TextSecondary,
            disabledSecondaryContentColor = SpotfurryColors.TextSecondary
        ),
        icon = {
            val bitmap = rememberSpotifyArtwork(song.coverUrl)
            val square = Modifier.size(40.dp).clip(RoundedCornerShape(4.dp))
            if (bitmap != null) key(bitmap) { MediaArtwork(bitmap.asPaintable(), null, square) }
            else Icon(
                Icons.Filled.Album.asPaintable(), null,
                square.background(SpotfurryColors.SurfaceElevated).padding(8.dp),
                tint = SpotfurryColors.TextSecondary
            )
        }
    )
}

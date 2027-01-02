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
import androidx.compose.material.icons.filled.Timer
import androidx.compose.material.icons.outlined.Timer
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.wear.compose.material3.Dialog
import androidx.wear.compose.material3.MaterialTheme
import com.weifurry.spotfurry.playback.SleepTimerPreset
import com.weifurry.spotfurry.playback.SleepTimerState
import com.weifurry.spotfurry.playback.formatSleepRemaining
import com.weifurry.spotfurry.playback.watchSleepTimer
import kotlinx.coroutines.delay
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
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
import com.google.android.horologist.media.ui.material3.components.display.MessageMediaDisplay
import com.weifurry.spotfurry.data.spotify.SpotifyLibrarySong
import com.weifurry.spotfurry.playback.WatchQueueView
import com.weifurry.spotfurry.presentation.components.TrackSubtitleRow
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
    onSelectLocal: (Int) -> Unit = {},
    onSleepTimerExpire: () -> Unit = {}
) {
    val page = state.queuePresentation(upcoming, queueMessage, localTitle, localArtist, localCover, watchQueue)
    val sleepState by watchSleepTimer.state.collectAsStateWithLifecycle()
    var showSleepDialog by remember { mutableStateOf(false) }
    var nowMs by remember { mutableLongStateOf(android.os.SystemClock.elapsedRealtime()) }
    LaunchedEffect(sleepState) {
        if (sleepState is SleepTimerState.Countdown) {
            while (watchSleepTimer.state.value is SleepTimerState.Countdown) {
                nowMs = android.os.SystemClock.elapsedRealtime()
                delay(1_000L)
            }
        }
    }
    val sleepLabel = when (sleepState) {
        is SleepTimerState.Off -> null
        is SleepTimerState.EndOfTrack -> "定时关闭 · 本曲结束"
        is SleepTimerState.Countdown -> {
            val left = watchSleepTimer.remainingMs(nowMs) ?: 0L
            "定时关闭 · ${formatSleepRemaining(left)}"
        }
    }
    val column = key(page.source, watchQueue?.session) {
        rememberResponsiveColumnState(
            contentPadding = { PaddingValues(start = 3.dp, end = 3.dp, top = 6.dp, bottom = 52.dp) },
            verticalArrangement = Arrangement.spacedBy(2.dp)
        )
    }
    ScreenScaffold(scrollState = column.state, timeText = {}) {
        ScalingLazyColumn(column, Modifier.background(SpotfurryColors.OledBlack)) {
            item(key = "header") {
                Text(
                    text = "队列",
                    modifier = Modifier.fillMaxWidth().padding(top = 6.dp),
                    color = Color.White,
                    fontSize = 17.sp,
                    fontWeight = FontWeight.Bold,
                    textAlign = TextAlign.Center
                )
            }
            page.source?.let { source ->
                item(key = "source") { QueuePlayingCaption(source, shuffling = page.controls?.shuffle == true) }
            }
            page.controls?.let { controls ->
                item(key = "controls") {
                    key(state.spotifyGeneration, state.remoteControlKey) {
                        QueueButtons(
                            controls = controls,
                            sleepActive = sleepState.active,
                            onToggleShuffle = onToggleShuffle,
                            onCycleRepeat = onCycleRepeat,
                            onOpenSleepTimer = { showSleepDialog = true }
                        )
                    }
                }
            }
            if (sleepLabel != null) {
                item(key = "sleep-status") {
                    Text(
                        text = sleepLabel,
                        modifier = Modifier.fillMaxWidth(.82f),
                        color = SpotfurryColors.Emerald,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Medium,
                        textAlign = TextAlign.Center,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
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
    Dialog(showSleepDialog, { showSleepDialog = false }) {
        SleepTimerDialog(
            state = sleepState,
            remainingLabel = sleepLabel,
            onSelect = { preset ->
                watchSleepTimer.schedule(preset, onSleepTimerExpire)
                showSleepDialog = false
            },
            onCancelTimer = {
                watchSleepTimer.cancel()
                showSleepDialog = false
            }
        )
    }
}

@Composable
private fun QueuePlayingCaption(source: String, shuffling: Boolean = false) {
    Text(
        buildAnnotatedString {
            withStyle(SpanStyle(color = SpotfurryColors.TextSecondary)) {
                append(if (shuffling) "随机播放 " else "正在播放 ")
            }
            withStyle(SpanStyle(color = Color.White, fontWeight = FontWeight.Medium)) { append(source) }
        },
        modifier = Modifier.fillMaxWidth(.82f),
        fontSize = 12.5.sp,
        textAlign = TextAlign.Center,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis
    )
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
    sleepActive: Boolean,
    onToggleShuffle: () -> Unit,
    onCycleRepeat: () -> Unit,
    onOpenSleepTimer: () -> Unit
) {
    val haptics = LocalHapticFeedback.current
    fun haptic(action: () -> Unit): () -> Unit = {
        haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
        action()
    }
    val button = Modifier.size(48.dp)
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
        MediaButton(
            onClick = haptic(onToggleShuffle), icon = Icons.Filled.Shuffle,
            contentDescription = if (controls.shuffle) "随机播放已开启" else "随机播放已关闭",
            modifier = button, iconSize = 26.dp, enabled = controls.canShuffle,
            colors = queueButtonColors(controls.shuffle)
        )
        MediaButton(
            onClick = haptic(onCycleRepeat),
            icon = if (controls.repeat == RepeatMode.Track) Icons.Filled.RepeatOne else Icons.Filled.Repeat,
            contentDescription = "循环模式：${controls.repeat.label}",
            modifier = button, iconSize = 26.dp, enabled = controls.canRepeat,
            colors = queueButtonColors(controls.repeat != RepeatMode.Off)
        )
        MediaButton(
            onClick = haptic(onOpenSleepTimer),
            icon = if (sleepActive) Icons.Filled.Timer else Icons.Outlined.Timer,
            contentDescription = if (sleepActive) "定时关闭已开启" else "定时关闭",
            modifier = button, iconSize = 26.dp, enabled = true,
            colors = queueButtonColors(sleepActive)
        )
    }
}

@Composable
private fun SleepTimerDialog(
    state: SleepTimerState,
    remainingLabel: String?,
    onSelect: (SleepTimerPreset) -> Unit,
    onCancelTimer: () -> Unit
) {
    val column = rememberBrowseColumn()
    ScreenScaffold(scrollState = column.state, timeText = {}) {
        ScalingLazyColumn(column, Modifier.background(SpotfurryColors.OledBlack)) {
            item(key = "title") { BrowseHeading("定时关闭") }
            if (remainingLabel != null) {
                item(key = "active") {
                    Text(
                        text = remainingLabel,
                        modifier = Modifier.fillMaxWidth(.86f).padding(bottom = 4.dp),
                        color = SpotfurryColors.Emerald,
                        style = MaterialTheme.typography.bodySmall,
                        textAlign = TextAlign.Center
                    )
                }
            }
            SleepTimerPreset.entries.forEach { preset ->
                val selected = when (state) {
                    is SleepTimerState.EndOfTrack -> preset == SleepTimerPreset.END_OF_TRACK
                    is SleepTimerState.Countdown -> preset.durationMs == state.durationMs
                    is SleepTimerState.Off -> false
                }
                item(key = "preset-${preset.name}") {
                    Chip(
                        label = preset.label,
                        onClick = { onSelect(preset) },
                        modifier = Modifier.fillMaxWidth(.86f),
                        colors = pillChipColors(active = selected)
                    )
                }
            }
            if (state.active) {
                item(key = "off") {
                    androidx.compose.foundation.layout.Box(Modifier.padding(top = 6.dp)) {
                        OutlinedPillButton(label = "关闭定时", onClick = onCancelTimer)
                    }
                }
            }
        }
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
    androidx.wear.compose.material.Chip(
        label = {
            Text(
                text = title,
                color = color,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                fontWeight = FontWeight.Medium
            )
        },
        secondaryLabel = artist?.let {
            { TrackSubtitleRow(text = it, explicit = song.explicit) }
        },
        modifier = row.fillMaxWidth(),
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
            val square = Modifier.size(48.dp).clip(RoundedCornerShape(4.dp))
            if (bitmap != null) key(bitmap) { MediaArtwork(bitmap.asPaintable(), null, square) }
            else Icon(
                Icons.Filled.Album.asPaintable(), null,
                square.background(SpotfurryColors.SurfaceElevated).padding(10.dp),
                tint = SpotfurryColors.TextSecondary
            )
        }
    )
}

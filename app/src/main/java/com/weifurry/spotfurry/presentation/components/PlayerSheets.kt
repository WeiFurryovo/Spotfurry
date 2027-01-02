@file:OptIn(com.google.android.horologist.annotations.ExperimentalHorologistApi::class)

package com.weifurry.spotfurry.presentation.components

import android.graphics.Bitmap
import android.media.AudioManager
import android.os.Build
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Devices
import androidx.compose.material.icons.outlined.Headphones
import androidx.compose.material.icons.outlined.Watch
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import androidx.wear.compose.foundation.lazy.ScalingLazyListScope
import androidx.wear.compose.material3.Dialog
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.material3.ScreenScaffold
import com.google.android.horologist.audio.ui.VolumeUiState
import com.google.android.horologist.compose.layout.ScalingLazyColumn
import com.google.android.horologist.compose.layout.rememberResponsiveColumnState
import com.google.android.horologist.images.base.paintable.BitmapPaintable.Companion.asPaintable
import com.google.android.horologist.media.ui.material3.components.MediaArtwork
import com.google.android.horologist.media.ui.material3.components.background.ArtworkImageBackground
import com.google.android.horologist.media.ui.material3.screens.entity.DefaultEntityScreenHeader
import com.weifurry.spotfurry.connect.ConnectDevice
import com.weifurry.spotfurry.presentation.player.rememberInteractive
import com.weifurry.spotfurry.presentation.theme.SpotfurryColors
import kotlinx.coroutines.delay

@Composable
internal fun PlayerMenu(
    visible: Boolean,
    title: String,
    onDismiss: () -> Unit,
    cover: Bitmap? = null,
    items: ScalingLazyListScope.() -> Unit
) {
    Dialog(visible, onDismiss) {
        val column = rememberResponsiveColumnState(
            contentPadding = { PaddingValues(start = 6.dp, end = 6.dp, top = 12.dp, bottom = 44.dp) },
            verticalArrangement = Arrangement.spacedBy(2.dp)
        )
        Box(Modifier.fillMaxSize().background(SpotfurryColors.OledBlack)) {
            if (cover != null) {
                ArtworkImageBackground(
                    artwork = remember(cover) { cover.asPaintable() },
                    colorScheme = MaterialTheme.colorScheme.copy(
                        background = Color.Black,
                        primaryContainer = Color.Transparent,
                        onPrimary = Color.Black
                    )
                )
                Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.25f)))
            }
            ScreenScaffold(scrollState = column.state, timeText = {}) {
                ScalingLazyColumn(column, Modifier.fillMaxSize()) {
                    item(key = "heading") {
                        if (cover != null) {
                            MediaArtwork(
                                cover.asPaintable(),
                                title,
                                Modifier.size(58.dp).clip(RoundedCornerShape(6.dp))
                            )
                        } else {
                            DefaultEntityScreenHeader(title)
                        }
                    }
                    items()
                }
            }
        }
    }
}

@Composable
internal fun VolumePanel(
    visible: Boolean,
    title: String,
    percent: Int?,
    onDismiss: () -> Unit,
    remote: Boolean,
    sourceAction: PlayerAction? = null,
    connectDevices: List<ConnectDevice>? = null,
    connectStatus: String? = null,
    onStep: (Int) -> Unit
) {
    Dialog(visible, onDismiss) {
        DeviceVolumePage(
            name = title.trim().ifEmpty { "播放设备" },
            source = when {
                !remote -> "演示"
                connectDevices != null -> "Spotify Connect"
                else -> "遥控播放"
            },
            icon = Icons.Outlined.Devices,
            level = percent?.let { volumeLevel(it, max = 100) },
            interactive = visible && rememberInteractive(),
            onStep = onStep, sourceAction = sourceAction,
            connectDevices = connectDevices.takeIf { remote }, connectStatus = connectStatus.takeIf { remote }
        )
    }
}

/** Only the explicitly opened local control can change STREAM_MUSIC. */
@Composable
internal fun LocalVolumePanel(
    visible: Boolean, interactive: Boolean, sourceAction: PlayerAction? = null, onDismiss: () -> Unit
) {
    Dialog(visible, onDismiss) {
        val context = LocalContext.current.applicationContext
        val manager = remember(context) { context.getSystemService(AudioManager::class.java) }
        val stream = AudioManager.STREAM_MUSIC
        val lifecycle = LocalLifecycleOwner.current.lifecycle
        val active = visible && interactive
        var output by remember(active) { mutableStateOf<String?>(null) }
        var level by remember(active) { mutableStateOf<VolumeUiState?>(null) }
        var restricted by remember(active) { mutableStateOf(false) }

        fun readVolume() {
            level = try {
                if (manager == null || restricted || manager.isVolumeFixed) null else volumeLevel(
                    current = manager.getStreamVolume(stream),
                    max = manager.getStreamMaxVolume(stream),
                    min = if (Build.VERSION.SDK_INT >= 28) manager.getStreamMinVolume(stream) else 0
                )
            } catch (_: SecurityException) {
                restricted = true
                null
            }
        }
        LaunchedEffect(active, lifecycle, manager) {
            if (active) lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
                restricted = false
                while (true) {
                    output = context.selectedMediaOutput(manager)
                    readVolume()
                    delay(750L)
                }
            }
        }
        DeviceVolumePage(
            name = output ?: "这只手表",
            source = "这只手表",
            icon = if (output == null) Icons.Outlined.Watch else Icons.Outlined.Headphones,
            level = level,
            interactive = active,
            onConnect = { context.openBluetoothSettings() },
            sourceAction = sourceAction,
            onStep = { direction ->
                if (active && lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) &&
                    manager != null && !restricted && level.canStep(direction)
                ) {
                    try {
                        val adjustment = if (direction == 1) AudioManager.ADJUST_RAISE else AudioManager.ADJUST_LOWER
                        manager.adjustStreamVolume(stream, adjustment, 0)
                        readVolume()
                    } catch (_: SecurityException) {
                        restricted = true
                        level = null
                        Toast.makeText(context, "系统限制了音量调整", Toast.LENGTH_SHORT).show()
                    }
                }
            }
        )
    }
}

@file:OptIn(com.google.android.horologist.annotations.ExperimentalHorologistApi::class)

package com.weifurry.spotfurry.presentation.components

import android.media.AudioManager
import android.os.Build
import android.widget.Toast
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Devices
import androidx.compose.material.icons.filled.Headphones
import androidx.compose.material.icons.filled.Watch
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import androidx.wear.compose.foundation.lazy.TransformingLazyColumn
import androidx.wear.compose.foundation.lazy.TransformingLazyColumnScope
import androidx.wear.compose.foundation.lazy.rememberTransformingLazyColumnState
import androidx.wear.compose.material3.Dialog
import androidx.wear.compose.material3.EdgeButton
import androidx.wear.compose.material3.EdgeButtonSize
import androidx.wear.compose.material3.ListHeader
import androidx.wear.compose.material3.ScreenScaffold
import androidx.wear.compose.material3.Text
import androidx.wear.compose.material3.lazy.TransformationSpec
import androidx.wear.compose.material3.lazy.rememberTransformationSpec
import com.google.android.horologist.audio.ui.VolumeUiState
import com.weifurry.spotfurry.connect.ConnectDevice
import com.weifurry.spotfurry.presentation.player.rememberInteractive
import kotlinx.coroutines.delay

@Composable
internal fun PlayerMenu(
    visible: Boolean,
    title: String,
    onDismiss: () -> Unit,
    items: TransformingLazyColumnScope.(TransformationSpec) -> Unit
) {
    Dialog(visible, onDismiss) {
        val list = rememberTransformingLazyColumnState()
        val spec = rememberTransformationSpec()
        ScreenScaffold(scrollState = list, edgeButton = {
            EdgeButton(onClick = onDismiss, buttonSize = EdgeButtonSize.ExtraSmall) { Text("返回播放") }
        }) { padding ->
            TransformingLazyColumn(state = list, contentPadding = padding, modifier = Modifier.fillMaxSize()) {
                item(key = "heading") { ListHeader(Modifier.fillMaxWidth()) { Text(title) } }
                items(spec)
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
                connectDevices != null -> "本机账号遥控 · Desktop"
                else -> "Web 账号遥控"
            },
            icon = Icons.Filled.Devices,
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
            name = output ?: "媒体输出",
            source = "这只手表",
            icon = if (output == null) Icons.Filled.Watch else Icons.Filled.Headphones,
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

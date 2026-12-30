@file:OptIn(com.google.android.horologist.annotations.ExperimentalHorologistApi::class)

package com.weifurry.spotfurry.presentation.components

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.MediaRouter
import android.os.Build
import android.provider.Settings
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.progressSemantics
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.VolumeDown
import androidx.compose.material.icons.automirrored.rounded.VolumeUp
import androidx.compose.material.icons.filled.Bluetooth
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import androidx.wear.compose.material.ChipDefaults
import androidx.wear.compose.material3.IconButtonDefaults
import androidx.wear.compose.material3.LinearProgressIndicator
import androidx.wear.compose.material3.LinearProgressIndicatorDefaults
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.material3.ProgressIndicatorDefaults
import androidx.wear.compose.material3.ScreenScaffold
import androidx.wear.compose.material3.Text
import com.google.android.horologist.audio.ui.VolumeUiState
import com.google.android.horologist.audio.ui.material3.components.actions.VolumeButton
import com.google.android.horologist.compose.layout.ScalingLazyColumn
import com.google.android.horologist.compose.layout.rememberResponsiveColumnState
import com.google.android.horologist.compose.material.Chip
import com.google.android.horologist.compose.material.Icon
import com.google.android.horologist.compose.material.ResponsiveListHeader
import com.google.android.horologist.images.base.paintable.ImageVectorPaintable.Companion.asPaintable
import com.google.android.horologist.media.ui.material3.composables.MarqueeText
import com.weifurry.spotfurry.connect.ConnectDevice
import com.weifurry.spotfurry.presentation.theme.SpotfurryColors
import kotlinx.coroutines.delay

internal fun volumeLevel(current: Int, max: Int, min: Int = 0): VolumeUiState? =
    if (min >= 0 && max > min && current in min..max) VolumeUiState(current, max, min) else null

internal fun VolumeUiState?.canStep(direction: Int): Boolean = this != null && when (direction) {
    -1 -> !isMin
    1 -> !isMax
    else -> false
}

internal val VolumeUiState.fraction: Float get() = (current - min).toFloat() / (max - min)

internal val ConnectDevice.connectDisplayName: String
    get() = name.trim().takeUnless { it.isEmpty() || it.equals(id, ignoreCase = true) } ?: "未命名设备"

/** The roster is informational, not a set of playback destinations. */
@Composable
private fun ConnectDeviceRow(device: ConnectDevice) {
    val activity = if (device.active) "当前活跃" else "其他在线"
    val status = if (device.controllable) activity else "$activity · 只读"
    Column(
        Modifier.fillMaxWidth(.78f).padding(vertical = 4.dp).semantics(mergeDescendants = true) {},
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        MarqueeText(
            device.connectDisplayName, Modifier.fillMaxWidth(), textAlign = TextAlign.Center,
            color = if (device.active) SpotfurryColors.Emerald else SpotfurryColors.TextPrimary,
            style = MaterialTheme.typography.titleSmall, edgeGradientWidth = 8.dp
        )
        Text(status, color = SpotfurryColors.TextSecondary, style = MaterialTheme.typography.labelSmall)
    }
}

/** Shared presentation only: the owner supplies either a remote callback or a local stream control. */
@Composable
internal fun DeviceVolumePage(
    name: String,
    source: String,
    icon: ImageVector,
    level: VolumeUiState?,
    interactive: Boolean,
    onStep: (Int) -> Unit,
    onConnect: (() -> Unit)? = null,
    sourceAction: PlayerAction? = null,
    connectDevices: List<ConnectDevice>? = null,
    connectStatus: String? = null
) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val state by lifecycle.currentStateAsState()
    val enabled = interactive && state.isAtLeast(Lifecycle.State.RESUMED)
    val active by rememberUpdatedState(enabled)
    val latest by rememberUpdatedState(level)
    fun acceptsInput() = active && lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)

    // Show reported values only, never guess the outcome of a pending Connect request.
    var presses by remember(name, source, enabled, level != null) { mutableIntStateOf(0) }
    fun step(direction: Int) {
        if (!acceptsInput() || !latest.canStep(direction)) return
        presses++
        onStep(direction)
    }
    if (presses != 0) LaunchedEffect(presses, level) {
        delay(2_500L)
        presses = 0
    }

    val height = LocalConfiguration.current.screenHeightDp.dp
    val column = rememberResponsiveColumnState(
        contentPadding = {
            PaddingValues(top = height * (if (onConnect == null && connectDevices == null) .18f else .08f),
                bottom = height * .17f)
        },
        verticalArrangement = Arrangement.spacedBy(5.dp)
    )
    ScreenScaffold(scrollState = column.state, timeText = {}) {
        ScalingLazyColumn(column, Modifier.background(SpotfurryColors.OledBlack)) {
            item {
                Column(Modifier.fillMaxWidth(.76f), horizontalAlignment = Alignment.CenterHorizontally) {
                    Icon(icon.asPaintable(), null, Modifier.size((height * .18f).coerceIn(28.dp, 44.dp)),
                        tint = SpotfurryColors.Emerald)
                    val title = MaterialTheme.typography.titleMedium
                    val titleHeight = with(LocalDensity.current) { title.lineHeight.toDp() } + 6.dp
                    Box(Modifier.fillMaxWidth().height(titleHeight), contentAlignment = Alignment.Center) {
                        if (presses != 0 && level != null) {
                            LinearProgressIndicator(
                                progress = { level.fraction },
                                modifier = Modifier.fillMaxWidth().progressSemantics(level.fraction)
                                    .semantics { contentDescription = "$source 音量" },
                                colors = ProgressIndicatorDefaults.colors(
                                    indicatorColor = SpotfurryColors.Emerald, trackColor = SpotfurryColors.SurfaceOutline
                                ),
                                strokeWidth = LinearProgressIndicatorDefaults.StrokeWidthSmall
                            )
                        } else {
                            MarqueeText(name, Modifier.fillMaxWidth(), textAlign = TextAlign.Center,
                                color = SpotfurryColors.Emerald, style = title, edgeGradientWidth = 8.dp)
                        }
                    }
                    Text(source, color = SpotfurryColors.TextSecondary, style = MaterialTheme.typography.bodyMedium,
                        textAlign = TextAlign.Center)
                }
            }
            item {
                val colors = IconButtonDefaults.iconButtonColors(contentColor = SpotfurryColors.TextPrimary)
                Row(Modifier.fillMaxWidth(if (level == null) .94f else .66f),
                    horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    VolumeButton(
                        onVolumeClick = { step(-1) }, modifier = Modifier.size(48.dp),
                        imageVector = Icons.AutoMirrored.Rounded.VolumeDown, buttonColors = colors,
                        contentDescription = "$source 降低音量", enabled = enabled && level.canStep(-1)
                    )
                    if (level == null) Text("音量不可调", Modifier.weight(1f), textAlign = TextAlign.Center,
                        color = SpotfurryColors.TextSecondary, style = MaterialTheme.typography.labelSmall)
                    VolumeButton(
                        onVolumeClick = { step(1) }, modifier = Modifier.size(48.dp),
                        imageVector = Icons.AutoMirrored.Rounded.VolumeUp, buttonColors = colors,
                        contentDescription = "$source 提高音量", enabled = enabled && level.canStep(1)
                    )
                }
            }
            if (!connectStatus.isNullOrBlank()) item(key = "connect-status") {
                Text(connectStatus, Modifier.fillMaxWidth(.78f), textAlign = TextAlign.Center,
                    color = SpotfurryColors.TextSecondary, style = MaterialTheme.typography.bodySmall)
            }
            if (sourceAction != null) item(key = "playback-source") {
                Chip(label = sourceAction.label, icon = sourceAction.icon.asPaintable(),
                    modifier = Modifier.fillMaxWidth(.8f), enabled = enabled && sourceAction.enabled,
                    onClick = { if (acceptsInput() && sourceAction.enabled) sourceAction.click() },
                    colors = ChipDefaults.chipColors(backgroundColor = SpotfurryColors.SurfaceElevated,
                        contentColor = SpotfurryColors.TextPrimary))
            }
            if (!connectDevices.isNullOrEmpty()) {
                item(key = "connect-devices") {
                    ResponsiveListHeader(contentPadding = PaddingValues(vertical = 4.dp)) {
                        Text("Spotify Connect · ${connectDevices.size} 台", textAlign = TextAlign.Center,
                            color = SpotfurryColors.TextPrimary, style = MaterialTheme.typography.titleSmall)
                    }
                }
                items(count = connectDevices.size) { index -> ConnectDeviceRow(connectDevices[index]) }
            }
            if (onConnect != null) item {
                Chip(
                    label = "连接设备", icon = Icons.Filled.Bluetooth.asPaintable(),
                    modifier = Modifier.fillMaxWidth(.74f), enabled = enabled,
                    onClick = { if (acceptsInput()) onConnect() },
                    colors = ChipDefaults.chipColors(backgroundColor = SpotfurryColors.SurfaceElevated,
                        contentColor = SpotfurryColors.TextPrimary)
                )
            }
        }
    }
}

private val mediaAttributes by lazy {
    AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build()
}

/** Available/paired devices are NOT evidence of the selected media route. Never select one here. */
internal fun Context.selectedMediaOutput(manager: AudioManager?): String? {
    val selected = try {
        if (Build.VERSION.SDK_INT >= 33) {
            val device = manager?.getAudioDevicesForAttributes(mediaAttributes)?.singleOrNull() ?: return null
            when (device.type) {
                AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, AudioDeviceInfo.TYPE_BLE_HEADSET,
                AudioDeviceInfo.TYPE_USB_HEADSET, AudioDeviceInfo.TYPE_WIRED_HEADSET,
                AudioDeviceInfo.TYPE_WIRED_HEADPHONES -> device.productName
                else -> null
            }
        } else {
            getSystemService(MediaRouter::class.java)?.getSelectedRoute(MediaRouter.ROUTE_TYPE_LIVE_AUDIO)
                ?.takeIf { it.isEnabled && !it.isConnecting && it.deviceType == MediaRouter.RouteInfo.DEVICE_TYPE_BLUETOOTH &&
                    it.playbackType == MediaRouter.RouteInfo.PLAYBACK_TYPE_LOCAL }?.name
        }
    } catch (_: SecurityException) {
        null
    }
    return mediaOutputName(selected?.toString(), Build.MODEL)
}

private val hardwareAddress = Regex("(?i)([a-f0-9]{2}[:-]){5}[a-f0-9]{2}")

internal fun mediaOutputName(raw: String?, model: String): String? = raw?.trim()?.takeUnless {
    it.isEmpty() || it.equals(model, true) || it.equals("unknown", true) || it.equals("null", true) ||
        hardwareAddress.matches(it)
}

internal fun Context.openBluetoothSettings() {
    for (action in listOf(Settings.ACTION_BLUETOOTH_SETTINGS, Settings.ACTION_SETTINGS)) {
        try {
            startActivity(Intent(action).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            return
        } catch (_: ActivityNotFoundException) {
            // A watch may not expose the Bluetooth deep link.
        } catch (_: SecurityException) {
            // A managed watch can also restrict Settings activities.
        }
    }
    Toast.makeText(this, "无法打开设置，请在手表上手动连接蓝牙设备", Toast.LENGTH_SHORT).show()
}

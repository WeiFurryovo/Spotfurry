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
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.progressSemantics
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.VolumeDown
import androidx.compose.material.icons.automirrored.outlined.VolumeUp
import androidx.compose.material.icons.filled.Bluetooth
import androidx.compose.material.icons.outlined.Devices
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.material3.ScreenScaffold
import androidx.wear.compose.material3.Text
import com.google.android.horologist.audio.ui.VolumeUiState
import com.google.android.horologist.compose.material.Icon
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
    val tint = if (device.active) SpotfurryColors.Emerald else SpotfurryColors.TextSecondary
    Row(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = 34.dp, vertical = 9.dp)
            .semantics(mergeDescendants = true) {},
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Icon(Icons.Outlined.Devices.asPaintable(), null, Modifier.size(20.dp), tint = tint)
        MarqueeText(
            device.connectDisplayName,
            Modifier.weight(1f),
            textAlign = TextAlign.Start,
            color = tint,
            style = MaterialTheme.typography.titleSmall.copy(fontSize = 14.sp, fontWeight = FontWeight.SemiBold),
            edgeGradientWidth = 8.dp
        )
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

    val haptics = LocalHapticFeedback.current
    // Show reported values only, never guess the outcome of a pending Connect request.
    var presses by remember(name, source, enabled, level != null) { mutableIntStateOf(0) }
    fun step(direction: Int, withHaptic: Boolean = true) {
        if (!acceptsInput() || !latest.canStep(direction)) return
        if (withHaptic) haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
        presses++
        onStep(direction)
    }
    if (presses != 0) LaunchedEffect(presses, level) {
        delay(2_500L)
        presses = 0
    }

    val scrollState = rememberScrollState()
    val domeBrush = remember {
        Brush.verticalGradient(listOf(SpotfurryColors.VolumeDomeTop, SpotfurryColors.VolumeDomeBottom))
    }
    ScreenScaffold(scrollState = scrollState, timeText = {}) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .background(SpotfurryColors.OledBlack)
                .rotaryVolumeControl(enabled = enabled && level != null) { direction ->
                    step(direction, withHaptic = false)
                }
                .verticalScroll(scrollState)
                .padding(bottom = 44.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            // Full-bleed dark emerald dome hugging the top round bezel (matches Wear OS Spotify)
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(bottomStart = 24.dp, bottomEnd = 24.dp))
                    .background(domeBrush)
                    .padding(start = 10.dp, end = 10.dp, top = 8.dp, bottom = 10.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Icon(icon.asPaintable(), null, Modifier.size(20.dp), tint = Color.White)
                Spacer(Modifier.height(4.dp))
                Box(
                    modifier = Modifier.fillMaxWidth(.64f).height(24.dp),
                    contentAlignment = Alignment.Center
                ) {
                    if (presses != 0 && level != null) {
                        VolumeProgressPill(
                            fraction = level.fraction.coerceIn(0f, 1f),
                            description = "$source 音量"
                        )
                    } else {
                        MarqueeText(
                            name,
                            Modifier.fillMaxWidth(),
                            textAlign = TextAlign.Center,
                            color = Color.White,
                            style = MaterialTheme.typography.titleMedium.copy(
                                fontSize = 15.5.sp,
                                fontWeight = FontWeight.Normal
                            ),
                            edgeGradientWidth = 8.dp
                        )
                    }
                }
                Spacer(Modifier.height(8.dp))
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    VolumePillControl(
                        icon = Icons.AutoMirrored.Outlined.VolumeDown,
                        description = "$source 降低音量",
                        enabled = enabled && level.canStep(-1),
                        modifier = Modifier.weight(1f),
                        onClick = { step(-1) }
                    )
                    VolumePillControl(
                        icon = Icons.AutoMirrored.Outlined.VolumeUp,
                        description = "$source 提高音量",
                        enabled = enabled && level.canStep(1),
                        modifier = Modifier.weight(1f),
                        onClick = { step(1) }
                    )
                }
                if (level == null) {
                    Spacer(Modifier.height(4.dp))
                    Text(
                        "音量不可调",
                        color = SpotfurryColors.TextSecondary,
                        style = MaterialTheme.typography.labelSmall
                    )
                }
            }

            Spacer(Modifier.height(10.dp))

            if (onConnect != null) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 10.dp)
                        .height(48.dp)
                        .clip(CircleShape)
                        .background(SpotfurryColors.PillDark)
                        .clickable(enabled = enabled, role = Role.Button) {
                            if (acceptsInput()) onConnect()
                        }
                        .padding(horizontal = 16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp, Alignment.CenterHorizontally)
                ) {
                    Icon(Icons.Filled.Bluetooth.asPaintable(), null, Modifier.size(20.dp), tint = Color.White)
                    Text(
                        text = "连接设备",
                        color = Color.White,
                        fontSize = 15.sp,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }

            if (sourceAction != null) {
                Spacer(Modifier.height(4.dp))
                val actionEnabled = enabled && sourceAction.enabled
                val tint = if (actionEnabled) SpotfurryColors.TextSecondary else SpotfurryColors.TextSecondary.copy(alpha = 0.45f)
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 34.dp, vertical = 10.dp)
                        .clip(RoundedCornerShape(16.dp))
                        .clickable(enabled = actionEnabled, role = Role.Button) {
                            if (acceptsInput() && sourceAction.enabled) sourceAction.click()
                        },
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Icon(sourceAction.icon.asPaintable(), null, Modifier.size(20.dp), tint = tint)
                    Text(
                        text = sourceAction.label,
                        color = tint,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }

            if (!connectDevices.isNullOrEmpty()) {
                connectDevices.forEach { device ->
                    ConnectDeviceRow(device)
                }
            } else if (!connectStatus.isNullOrBlank()) {
                Spacer(Modifier.height(6.dp))
                Text(
                    connectStatus,
                    Modifier.fillMaxWidth(.8f),
                    textAlign = TextAlign.Center,
                    color = SpotfurryColors.TextSecondary,
                    style = MaterialTheme.typography.bodySmall,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}

@Composable
private fun VolumeProgressPill(fraction: Float, description: String) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(8.dp)
            .clip(CircleShape)
            .background(Color.White.copy(alpha = 0.16f))
            .progressSemantics(fraction)
            .semantics { contentDescription = description }
    ) {
        if (fraction > 0f) {
            Box(
                modifier = Modifier
                    .fillMaxHeight()
                    .fillMaxWidth(fraction.coerceIn(0.05f, 1f))
                    .clip(CircleShape)
                    .background(SpotfurryColors.Emerald)
            )
        }
    }
}

@Composable
private fun VolumePillControl(
    icon: ImageVector,
    description: String,
    enabled: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    Box(
        modifier = modifier
            .height(56.dp)
            .clip(CircleShape)
            .background(if (enabled) SpotfurryColors.VolumePill else SpotfurryColors.VolumePill.copy(alpha = 0.45f))
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .semantics {
                contentDescription = description
                role = Role.Button
            },
        contentAlignment = Alignment.Center
    ) {
        Icon(
            paintable = icon.asPaintable(),
            contentDescription = null,
            modifier = Modifier.size(26.dp),
            tint = if (enabled) Color.White else Color.White.copy(alpha = 0.35f)
        )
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

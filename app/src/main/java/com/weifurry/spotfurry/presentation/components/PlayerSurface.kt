@file:OptIn(com.google.android.horologist.annotations.ExperimentalHorologistApi::class)

package com.weifurry.spotfurry.presentation.components

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Devices
import androidx.compose.material.icons.outlined.Watch
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import kotlinx.coroutines.delay
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.wear.compose.material3.IconButtonDefaults
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.material3.ScreenScaffold
import androidx.wear.compose.material3.Text
import com.google.android.horologist.images.base.paintable.BitmapPaintable.Companion.asPaintable
import com.google.android.horologist.media.ui.material3.components.ButtonGroupLayout
import com.google.android.horologist.media.ui.material3.components.PlayPauseProgressButton
import com.google.android.horologist.media.ui.material3.components.background.ArtworkImageBackground
import com.google.android.horologist.media.ui.material3.components.background.ColorBackground
import com.google.android.horologist.media.ui.material3.components.controls.MediaButton
import com.google.android.horologist.media.ui.material3.components.controls.PlayButton
import com.google.android.horologist.media.ui.material3.composables.MarqueeText
import com.google.android.horologist.media.ui.material3.screens.player.PlayerScreen
import com.google.android.horologist.media.ui.state.model.TrackPositionUiModel
import com.weifurry.spotfurry.presentation.theme.SpotfurryColors
import kotlin.time.Duration.Companion.milliseconds

internal data class PlayerAction(
    val icon: ImageVector,
    val label: String,
    val enabled: Boolean = true,
    val accent: Boolean = false,
    val click: () -> Unit
)

/** Bind existing actions to Horologist slots. A stop/retry command is never a skip/play command. */
@Composable
internal fun PlayerSurface(
    title: String,
    subtitle: String,
    header: PlayerAction,
    previous: PlayerAction,
    primary: PlayerAction,
    next: PlayerAction,
    shortcut: PlayerAction,
    progress: Float?,
    durationMs: Long,
    timeLabel: String,
    onVolume: (() -> Unit)?,
    endAction: PlayerAction,
    playing: Boolean?,
    trackControls: Boolean = false,
    coverUrl: String? = null,
    watchOutput: Boolean = false,
    songMenuEnabled: Boolean = true,
    rotaryEnabled: Boolean = false,
    rotaryVolumeFraction: Float? = null,
    onRotaryVolumeStep: ((Int) -> Unit)? = null
) {
    val config = LocalConfiguration.current
    val haptics = LocalHapticFeedback.current
    val layout = remember(config.screenWidthDp, config.screenHeightDp) {
        PlayerLayout(config.screenWidthDp.toFloat(), config.screenHeightDp.toFloat())
    }
    var rotaryTicks by remember { mutableIntStateOf(0) }
    if (rotaryTicks > 0) LaunchedEffect(rotaryTicks, rotaryVolumeFraction) {
        delay(2_000L)
        rotaryTicks = 0
    }
    fun hapticClick(action: () -> Unit): () -> Unit = {
        haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
        action()
    }
    val artwork = rememberSpotifyArtwork(coverUrl)
    val accent = remember(artwork) { artwork?.let(::artworkAccent) ?: SpotfurryColors.TextSecondary }
    val subtitleColor = if (playing == true) accent else SpotfurryColors.TextSecondary
    val light = IconButtonDefaults.iconButtonColors(contentColor = Color.White)
    val white = IconButtonDefaults.filledIconButtonColors(containerColor = Color.White, contentColor = Color.Black)
    val playingColors = IconButtonDefaults.filledIconButtonColors(
        containerColor = Color.Black.copy(alpha = .45f), contentColor = Color.White
    )
    val selected = IconButtonDefaults.iconButtonColors(contentColor = SpotfurryColors.Emerald)
    // Horologist's indicator is display-only: no scrub or seek callback on the ring.
    val position = progress?.takeIf { playing == true && it.isFinite() && durationMs > 0 }?.coerceIn(0f, 1f)?.let {
        TrackPositionUiModel.Actual(it, durationMs.milliseconds, durationMs.milliseconds * it.toDouble())
    } ?: TrackPositionUiModel.Hidden
    val left = onVolume?.let {
        PlayerAction(if (watchOutput) Icons.Outlined.Watch else Icons.Outlined.Devices, "播放设备和音量", click = it)
    } ?: header
    val actions = if (layout.threeActions) listOf(left, shortcut, endAction) else listOf(left, endAction)
    ScreenScaffold { _ ->
        Box(
            Modifier
                .fillMaxSize()
                .then(
                    if (onRotaryVolumeStep != null) Modifier.rotaryVolumeControl(rotaryEnabled) { dir ->
                        rotaryTicks++
                        onRotaryVolumeStep(dir)
                    } else Modifier
                )
        ) {
            PlayerScreen(
                modifier = Modifier.songMenuSwipe(songMenuEnabled && header.enabled, header.click),
            background = {
                if (artwork == null) ColorBackground(Color.Black, background = Color.Black)
                else ArtworkImageBackground(
                    artwork = remember(artwork) { artwork.asPaintable() },
                    colorScheme = MaterialTheme.colorScheme.copy(
                        background = Color.Black, primaryContainer = Color.Transparent, onPrimary = Color.Black
                    )
                )
            },
            mediaDisplay = {
                Column(
                    Modifier.fillMaxWidth().clickable(role = Role.Button, onClickLabel = header.label, onClick = header.click),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    MarqueeText(
                        text = title, modifier = Modifier.fillMaxWidth(.68f), textAlign = TextAlign.Center,
                        edgeGradientWidth = 8.dp, color = Color.White,
                        style = MaterialTheme.typography.titleMedium.copy(
                            fontWeight = FontWeight.Bold, fontSize = if (layout.large) 17.sp else 15.sp,
                            lineHeight = 20.sp
                        )
                    )
                    Text(
                        text = subtitle, color = subtitleColor, modifier = Modifier.fillMaxWidth(if (layout.large) .74f else .78f),
                        maxLines = 1, overflow = TextOverflow.Ellipsis, textAlign = TextAlign.Center,
                        style = MaterialTheme.typography.bodyMedium
                    )
                }
            },
            controlButtons = {
                ButtonGroupLayout(
                    leftButton = {
                        val side = Modifier.weight(1f).fillMaxHeight()
                        MediaButton(
                            hapticClick(previous.click), previous.icon, previous.label, enabled = previous.enabled,
                            colors = light, iconSize = layout.sideIcon.dp, modifier = side
                        )
                    },
                    middleButton = {
                        val center = Modifier.minWidth(layout.ring.dp).weight(.5f).size(layout.ring.dp)
                            .semantics { stateDescription = timeLabel }
                        if (playing != null) {
                            // Horologist reuses its modifier on both the box and the inner button.
                            // Keep the group constraints and padding outside so they apply only once.
                            Box(center.padding(layout.buttonPadding(playing).dp), contentAlignment = Alignment.Center) {
                                if (!playing) PlayButton(
                                    onClick = hapticClick(primary.click), enabled = primary.enabled,
                                    contentDescription = primary.label, colors = white,
                                    iconSize = layout.icon.dp, modifier = Modifier.fillMaxSize()
                                ) else {
                                    PlayPauseProgressButton(
                                        onPlayClick = hapticClick(primary.click), onPauseClick = hapticClick(primary.click), playing = true,
                                        enabled = primary.enabled, colors = playingColors,
                                        iconSize = layout.icon.dp, trackPositionUiModel = position,
                                        progressStrokeWidth = layout.stroke.dp, indicatorColor = SpotfurryColors.Emerald,
                                        trackColor = Color.White.copy(alpha = .24f), modifier = Modifier.fillMaxSize()
                                    )
                                    val fraction = progress?.takeIf { it.isFinite() && durationMs > 0 }?.coerceIn(0f, 1f)
                                    if (fraction != null) {
                                        Canvas(Modifier.fillMaxSize()) {
                                            val strokePx = layout.stroke.dp.toPx()
                                            val radius = size.minDimension / 2f - strokePx / 2f
                                            val rad = (-90.0 + 360.0 * fraction) * PI / 180.0
                                            val dot = Offset(
                                                this.center.x + (radius * cos(rad)).toFloat(),
                                                this.center.y + (radius * sin(rad)).toFloat()
                                            )
                                            drawCircle(Color.White, radius = strokePx * 1.15f, center = dot)
                                        }
                                    }
                                }
                            }
                        } else MediaButton(
                            hapticClick(primary.click), primary.icon, primary.label, enabled = primary.enabled,
                            modifier = center, colors = white, iconSize = layout.icon.dp
                        )
                    },
                    rightButton = {
                        val side = Modifier.weight(1f).fillMaxHeight()
                        MediaButton(
                            hapticClick(next.click), next.icon, next.label, enabled = next.enabled,
                            colors = light, iconSize = layout.sideIcon.dp, modifier = side
                        )
                    }
                )
            },
            buttons = {
                Row(Modifier.width(layout.actionWidth.dp).fillMaxHeight(), verticalAlignment = Alignment.CenterVertically) {
                    actions.forEachIndexed { i, action ->
                        MediaButton(
                            onClick = action.click, icon = action.icon, contentDescription = action.label,
                            enabled = action.enabled, iconSize = if (layout.large) 30.dp else 24.dp,
                            colors = if (action.accent) selected else light,
                            modifier = Modifier.weight(1f).height(48.dp)
                                .offset(y = layout.utilityOffset(actions.size, i).dp)
                        )
                    }
                }
            }
            )
            RotaryVolumeArcOverlay(
                visible = rotaryTicks > 0,
                fraction = rotaryVolumeFraction
            )
        }
    }
}

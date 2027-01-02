@file:OptIn(com.google.android.horologist.annotations.ExperimentalHorologistApi::class)

package com.weifurry.spotfurry.presentation.components

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.wear.compose.material3.ScreenScaffold
import androidx.wear.compose.material3.Text
import com.google.android.horologist.compose.material.Icon
import com.google.android.horologist.images.base.paintable.ImageVectorPaintable.Companion.asPaintable
import com.weifurry.spotfurry.presentation.theme.SpotfurryColors
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.delay

/**
 * Full-bleed album cover visual mode above the Player screen (Page 0 of the 3-page vertical pager),
 * modeled after official Wear OS Spotify: large stylized top clock, edge-to-edge cover art,
 * single-tap play/pause, double-tap skip next, and rotary crown volume control.
 */
@Composable
internal fun FullCoverScreen(
    title: String?,
    coverUrl: String?,
    playing: Boolean,
    canSkipNext: Boolean,
    active: Boolean,
    rotaryVolumeFraction: Float?,
    onRotaryVolumeStep: ((Int) -> Unit)?,
    onTogglePlayPause: () -> Unit,
    onSkipNext: () -> Unit
) {
    val artwork = rememberSpotifyArtwork(coverUrl)
    val haptics = LocalHapticFeedback.current
    var clockText by remember { mutableStateOf(formatWatchClock()) }
    LaunchedEffect(active) {
        while (true) {
            clockText = formatWatchClock()
            val millisIntoMinute = System.currentTimeMillis() % 60_000L
            delay((60_000L - millisIntoMinute).coerceIn(1_000L, 60_000L))
        }
    }
    var rotaryTicks by remember { mutableIntStateOf(0) }
    if (rotaryTicks > 0) LaunchedEffect(rotaryTicks, rotaryVolumeFraction) {
        delay(2_000L)
        rotaryTicks = 0
    }
    val topScrim = remember {
        Brush.verticalGradient(
            0f to Color.Black.copy(alpha = 0.62f),
            0.38f to Color.Transparent,
            0.66f to Color.Transparent,
            1f to Color.Black.copy(alpha = 0.72f)
        )
    }

    ScreenScaffold(timeText = {}) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(SpotfurryColors.OledBlack)
                .then(
                    if (onRotaryVolumeStep != null) Modifier.rotaryVolumeControl(active) { dir ->
                        rotaryTicks++
                        onRotaryVolumeStep(dir)
                    } else Modifier
                )
                .pointerInput(title, canSkipNext, playing) {
                    detectTapGestures(
                        onTap = {
                            haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            onTogglePlayPause()
                        },
                        onDoubleTap = {
                            if (canSkipNext) {
                                haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                                onSkipNext()
                            }
                        }
                    )
                }
                .semantics {
                    contentDescription = if (title != null) {
                        "全屏封面：$title，单击播放或暂停，双击切下一首"
                    } else {
                        "全屏封面，上滑选择歌曲"
                    }
                }
        ) {
            if (artwork != null) {
                Image(
                    bitmap = remember(artwork) { artwork.asImageBitmap() },
                    contentDescription = title,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize()
                )
                Box(Modifier.fillMaxSize().background(topScrim))
            } else {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(
                            Brush.radialGradient(
                                listOf(SpotfurryColors.VolumeDomeTop, SpotfurryColors.OledBlack)
                            )
                        ),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        Icons.Filled.MusicNote.asPaintable(),
                        contentDescription = null,
                        modifier = Modifier.size(52.dp),
                        tint = Color.White.copy(alpha = 0.22f)
                    )
                }
            }

            // Large top stylized clock (matches Wear OS Spotify visual mode)
            Text(
                text = clockText,
                color = Color.White.copy(alpha = 0.94f),
                fontSize = 36.sp,
                fontWeight = FontWeight.ExtraBold,
                letterSpacing = (-1).sp,
                textAlign = TextAlign.Center,
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .padding(top = 18.dp)
            )

            // Bottom subtle track caption & gesture hint
            Column(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth(.76f)
                    .padding(bottom = 18.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(2.dp)
            ) {
                if (!title.isNullOrBlank()) {
                    Text(
                        text = title,
                        color = Color.White,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        textAlign = TextAlign.Center
                    )
                }
                Text(
                    text = when {
                        title.isNullOrBlank() -> "上滑进入播放器"
                        playing && canSkipNext -> "双击切歌"
                        playing -> "单击暂停"
                        else -> "单击继续播放"
                    },
                    color = Color.White.copy(alpha = 0.72f),
                    fontSize = 11.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    textAlign = TextAlign.Center
                )
            }

            RotaryVolumeArcOverlay(
                visible = rotaryTicks > 0,
                fraction = rotaryVolumeFraction
            )
        }
    }
}

private fun formatWatchClock(): String =
    SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date())

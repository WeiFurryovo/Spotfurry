package com.weifurry.spotfurry.presentation.routes

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.QueueMusic
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.filled.LibraryMusic
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Shuffle
import androidx.compose.material.icons.filled.SkipNext
import androidx.compose.material.icons.filled.SkipPrevious
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.scale
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.wear.compose.material3.Text
import com.weifurry.spotfurry.presentation.components.PrimaryPlayerButton
import com.weifurry.spotfurry.presentation.components.ProgressRing
import com.weifurry.spotfurry.presentation.components.SecondaryPlayerButton
import com.weifurry.spotfurry.presentation.components.SmallIconBubble
import com.weifurry.spotfurry.presentation.components.StatusPill
import com.weifurry.spotfurry.presentation.player.SpotfurryState
import com.weifurry.spotfurry.presentation.theme.SpotfurryColors

private val TouchSize = 48.dp

@Composable
internal fun HomeRoute(
    state: SpotfurryState,
    onTogglePlayPause: () -> Unit,
    onSkipPrevious: () -> Unit,
    onSkipNext: () -> Unit,
    onVolumeUp: () -> Unit,
    onToggleShuffle: () -> Unit,
    onOpenNowPlaying: () -> Unit,
    onOpenLibrary: () -> Unit,
    onOpenQueue: () -> Unit
) {
    BoxWithConstraints(
        modifier = Modifier.fillMaxSize().background(SpotfurryColors.OledBlack),
        contentAlignment = Alignment.Center
    ) {
        val screen = minOf(maxWidth, maxHeight)
        val glowSizePx = with(LocalDensity.current) { (screen - 12.dp).coerceAtLeast(1.dp).toPx() }
        Box(
            Modifier.size(screen).padding(6.dp).background(
                Brush.radialGradient(
                    colors = listOf(Color(0xFF0B2415), Color(0xFF040A07), SpotfurryColors.OledBlack),
                    center = Offset(glowSizePx * 0.5f, glowSizePx * 0.25f),
                    radius = (glowSizePx * 0.72f).coerceAtLeast(1f)
                ),
                CircleShape
            )
        )

        // On very small watches scale the entire grid, including its hit targets, together.
        val diameter = screen.coerceAtLeast(192.dp)
        val headerHeight = (diameter * 0.30f).coerceAtMost(88.dp)
        val ringSize = (diameter * 0.32f).coerceAtMost(80.dp)
        val mainSize = ringSize - 12.dp
        val utilitySize = if (diameter < 212.dp) 24.dp else 28.dp

        Column(
            modifier = Modifier.requiredSize(diameter).scale(screen / diameter),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center
        ) {
            Row(
                modifier = Modifier.fillMaxWidth().height(headerHeight)
                    .padding(start = diameter * 0.20f, end = diameter * 0.09f),
                verticalAlignment = Alignment.Bottom
            ) {
                TrackHeader(
                    state = state,
                    diameter = diameter,
                    modifier = Modifier.weight(1f).fillMaxHeight().clipToBounds()
                        .clickable(onClick = onOpenNowPlaying)
                )
                HomeShortcut(Icons.Filled.LibraryMusic, "打开音乐库", onOpenLibrary, utilitySize)
            }

            if (state.isSpotifyNotice) {
                PrimaryPlayerButton(
                    icon = Icons.Filled.LibraryMusic,
                    onClick = onOpenLibrary,
                    contentDescription = "打开音乐库",
                    size = mainSize,
                    accent = true
                )
                return@Column
            }

            Row(
                horizontalArrangement = Arrangement.spacedBy(diameter * 0.04f),
                verticalAlignment = Alignment.CenterVertically
            ) {
                SecondaryPlayerButton(
                    icon = Icons.Filled.SkipPrevious,
                    onClick = onSkipPrevious,
                    contentDescription = "上一首",
                    size = ringSize * 0.48f,
                    modifier = Modifier.size(TouchSize)
                )
                Box(Modifier.size(ringSize), contentAlignment = Alignment.Center) {
                    if (state.hasProgress) {
                        ProgressRing(progress = state.progress, modifier = Modifier.fillMaxSize())
                    }
                    PrimaryPlayerButton(
                        icon = if (state.isPlaying) Icons.Filled.Pause else Icons.Filled.PlayArrow,
                        onClick = onTogglePlayPause,
                        contentDescription = if (state.isPlaying) "暂停" else "播放",
                        size = mainSize,
                        accent = state.isPlaying
                    )
                }
                SecondaryPlayerButton(
                    icon = Icons.Filled.SkipNext,
                    onClick = onSkipNext,
                    contentDescription = "下一首",
                    size = ringSize * 0.48f,
                    modifier = Modifier.size(TouchSize)
                )
            }

            Row {
                if (state.volumePercent != null) {
                    HomeShortcut(Icons.AutoMirrored.Filled.VolumeUp, "音量加大", onVolumeUp, utilitySize)
                }
                HomeShortcut(
                    icon = Icons.Filled.Shuffle,
                    description = if (state.shuffleEnabled) "关闭随机播放" else "开启随机播放",
                    onClick = onToggleShuffle,
                    size = utilitySize,
                    highlighted = state.shuffleEnabled
                )
                HomeShortcut(Icons.AutoMirrored.Filled.QueueMusic, "打开播放队列", onOpenQueue, utilitySize)
            }
        }
    }
}

@Composable
private fun TrackHeader(state: SpotfurryState, diameter: Dp, modifier: Modifier) {
    val small = diameter < 216.dp
    val large = diameter >= 232.dp
    val density = LocalDensity.current
    // Keep all three single-line labels in the header without changing button or page density.
    val fontScale = density.fontScale.coerceAtMost(if (small) 1.1f else 1.15f)
    CompositionLocalProvider(LocalDensity provides Density(density.density, fontScale)) {
        Column(
            modifier = modifier,
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(2.dp, Alignment.CenterVertically)
        ) {
            StatusPill(text = state.playbackLabel, active = state.isPlaying)
            Text(
                text = state.currentTrack.title,
                fontSize = if (small) 15.sp else if (large) 20.sp else 17.sp,
                lineHeight = if (small) 18.sp else if (large) 24.sp else 21.sp,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                textAlign = TextAlign.Center,
                color = SpotfurryColors.TextPrimary
            )
            Text(
                text = state.currentTrack.artist,
                fontSize = if (small) 10.sp else if (large) 12.sp else 11.sp,
                lineHeight = if (small) 13.sp else if (large) 15.sp else 14.sp,
                color = SpotfurryColors.TextSecondary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                textAlign = TextAlign.Center
            )
        }
    }
}

@Composable
private fun HomeShortcut(
    icon: ImageVector,
    description: String,
    onClick: () -> Unit,
    size: Dp,
    highlighted: Boolean = false
) {
    SmallIconBubble(
        icon = icon,
        onClick = onClick,
        contentDescription = description,
        modifier = Modifier.size(TouchSize),
        size = size,
        iconSize = size * 0.6f,
        highlighted = highlighted,
        bubbleColor = SpotfurryColors.SurfaceCard,
        borderColor = SpotfurryColors.SurfaceOutline,
        iconTint = SpotfurryColors.TextPrimary
    )
}

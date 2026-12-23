package com.weifurry.spotfurry.presentation.components

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.SkipNext
import androidx.compose.material.icons.filled.SkipPrevious
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.wear.compose.material3.Icon
import androidx.wear.compose.material3.Text
import com.weifurry.spotfurry.presentation.theme.SpotfurryColors

@Composable
internal fun StatusPill(
    text: String,
    active: Boolean,
    modifier: Modifier = Modifier
) {
    Box(
        modifier =
            modifier
                .clip(RoundedCornerShape(50))
                .background(
                    if (active) SpotfurryColors.EmeraldContainer else SpotfurryColors.SurfaceCard
                )
                .border(
                    width = 1.dp,
                    color = if (active) SpotfurryColors.EmeraldBorder else SpotfurryColors.SurfaceOutline,
                    shape = RoundedCornerShape(50)
                )
                .padding(horizontal = 8.dp, vertical = 2.5.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = text,
            fontSize = 9.5.sp,
            lineHeight = 12.sp,
            fontWeight = FontWeight.Medium,
            color = if (active) SpotfurryColors.EmeraldSoft else SpotfurryColors.TextSecondary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            textAlign = TextAlign.Center
        )
    }
}

@Composable
internal fun ProgressRing(
    progress: Float,
    modifier: Modifier = Modifier
) {
    Canvas(modifier = modifier) {
        val strokeWidth = 3.5.dp.toPx()
        val inset = strokeWidth / 2
        val arcSize =
            Size(
                width = size.width - strokeWidth,
                height = size.height - strokeWidth
            )
        val topLeft = Offset(inset, inset)

        drawArc(
            color = SpotfurryColors.SurfaceElevated,
            startAngle = -220f,
            sweepAngle = 260f,
            useCenter = false,
            topLeft = topLeft,
            size = arcSize,
            style = Stroke(width = strokeWidth, cap = StrokeCap.Round)
        )
        drawArc(
            color = SpotfurryColors.Emerald,
            startAngle = -220f,
            sweepAngle = 260f * progress.coerceIn(0f, 1f),
            useCenter = false,
            topLeft = topLeft,
            size = arcSize,
            style = Stroke(width = strokeWidth, cap = StrokeCap.Round)
        )
    }
}

@Composable
internal fun PrimaryPlayerButton(
    icon: ImageVector,
    onClick: () -> Unit,
    contentDescription: String,
    modifier: Modifier = Modifier,
    size: Dp = 84.dp,
    accent: Boolean = true
) {
    Box(
        modifier =
            modifier
                .size(size)
                .clip(CircleShape)
                .background(if (accent) SpotfurryColors.Emerald else SpotfurryColors.SurfaceElevated)
                .border(
                    width = 1.dp,
                    color = if (accent) SpotfurryColors.EmeraldSoft.copy(alpha = 0.45f) else SpotfurryColors.SurfaceOutline,
                    shape = CircleShape
                )
                .clickable(onClick = onClick),
        contentAlignment = Alignment.Center
    ) {
        Icon(
            imageVector = icon,
            contentDescription = contentDescription,
            tint = if (accent) Color(0xFF00210C) else SpotfurryColors.TextPrimary,
            modifier = Modifier.size(size * 0.44f)
        )
    }
}

@Composable
internal fun SecondaryPlayerButton(
    icon: ImageVector,
    onClick: () -> Unit,
    contentDescription: String,
    size: Dp,
    modifier: Modifier = Modifier,
    enabled: Boolean = true
) {
    SmallIconBubble(
        icon = icon,
        onClick = onClick,
        contentDescription = contentDescription,
        modifier = modifier.alpha(if (enabled) 1f else 0.35f),
        size = size,
        iconSize = size * 0.48f,
        bubbleColor = SpotfurryColors.SurfaceCard,
        borderColor = SpotfurryColors.SurfaceOutline,
        iconTint = SpotfurryColors.TextPrimary,
        enabled = enabled
    )
}

@Composable
internal fun SmallIconBubble(
    icon: ImageVector,
    onClick: () -> Unit,
    contentDescription: String,
    modifier: Modifier = Modifier,
    size: Dp = 40.dp,
    iconSize: Dp = 19.dp,
    highlighted: Boolean = false,
    bubbleColor: Color = SpotfurryColors.SurfaceCard,
    borderColor: Color = SpotfurryColors.SurfaceOutline,
    iconTint: Color = SpotfurryColors.TextPrimary,
    enabled: Boolean = true
) {
    Box(
        modifier =
            modifier
                .clip(CircleShape)
                .then(if (enabled) Modifier.clickable(onClick = onClick) else Modifier),
        contentAlignment = Alignment.Center
    ) {
        Box(
            modifier =
                Modifier
                    .size(size)
                    .background(
                        if (highlighted) SpotfurryColors.EmeraldContainer else bubbleColor,
                        CircleShape
                    )
                    .border(
                        1.dp,
                        if (highlighted) SpotfurryColors.EmeraldBorder else borderColor,
                        CircleShape
                    ),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = icon,
                contentDescription = contentDescription,
                tint = if (highlighted) SpotfurryColors.EmeraldSoft else iconTint,
                modifier = Modifier.size(iconSize)
            )
        }
    }
}

/**
 * Compact horizontal smartwatch transport bar: [Prev]  (Play / Pause)  [Next].
 * Keeps primary media controls within one thumb reach without scrolling through text cards.
 */
@Composable
internal fun TransportCluster(
    isPlaying: Boolean,
    canPrevious: Boolean,
    canNext: Boolean,
    onPrevious: () -> Unit,
    onPlayPause: () -> Unit,
    onNext: () -> Unit,
    modifier: Modifier = Modifier,
    playEnabled: Boolean = true
) {
    Row(
        modifier = modifier.fillMaxWidth().padding(vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp, Alignment.CenterHorizontally),
        verticalAlignment = Alignment.CenterVertically
    ) {
        SecondaryPlayerButton(
            icon = Icons.Filled.SkipPrevious,
            onClick = onPrevious,
            contentDescription = "上一首",
            size = 40.dp,
            modifier = Modifier.size(48.dp),
            enabled = canPrevious
        )
        PrimaryPlayerButton(
            icon = if (isPlaying) Icons.Filled.Pause else Icons.Filled.PlayArrow,
            onClick = onPlayPause,
            contentDescription = if (isPlaying) "暂停" else "播放",
            size = 56.dp,
            accent = playEnabled,
            modifier = Modifier.alpha(if (playEnabled) 1f else 0.45f)
        )
        SecondaryPlayerButton(
            icon = Icons.Filled.SkipNext,
            onClick = onNext,
            contentDescription = "下一首",
            size = 40.dp,
            modifier = Modifier.size(48.dp),
            enabled = canNext
        )
    }
}

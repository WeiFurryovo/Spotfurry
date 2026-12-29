@file:OptIn(com.google.android.horologist.annotations.ExperimentalHorologistApi::class)

package com.weifurry.spotfurry.presentation.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.wear.compose.material3.IconButtonDefaults
import androidx.wear.compose.material3.Text
import com.google.android.horologist.media.ui.material3.components.controls.MediaButton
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
    MediaButton(
        onClick = onClick, icon = icon, contentDescription = contentDescription,
        modifier = modifier.size(size), enabled = enabled, iconSize = iconSize,
        border = BorderStroke(1.dp, if (highlighted) SpotfurryColors.EmeraldBorder else borderColor),
        colors = IconButtonDefaults.filledIconButtonColors(
            containerColor = if (highlighted) SpotfurryColors.EmeraldContainer else bubbleColor,
            contentColor = if (highlighted) SpotfurryColors.EmeraldSoft else iconTint
        )
    )
}

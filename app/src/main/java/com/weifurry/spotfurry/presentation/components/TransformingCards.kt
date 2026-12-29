@file:OptIn(com.google.android.horologist.annotations.ExperimentalHorologistApi::class)

package com.weifurry.spotfurry.presentation.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.wear.compose.foundation.lazy.TransformingLazyColumnItemScope
import androidx.wear.compose.material.ChipDefaults
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.material3.SurfaceTransformation as surfaceTransformation
import androidx.wear.compose.material3.Text
import androidx.wear.compose.material3.TitleCard
import androidx.wear.compose.material3.lazy.TransformationSpec
import androidx.wear.compose.material3.lazy.transformedHeight
import com.google.android.horologist.compose.material.Chip
import com.google.android.horologist.images.base.paintable.ImageVectorPaintable.Companion.asPaintable
import com.weifurry.spotfurry.presentation.theme.SpotfurryColors

internal enum class TileTone {
    DEFAULT,
    PRIMARY,
    INFO,
    DANGER,
    SUBTLE
}

internal enum class BannerTone {
    NEUTRAL,
    SUCCESS,
    WARNING,
    ERROR
}

@Composable
internal fun SectionLabel(
    text: String,
    modifier: Modifier = Modifier
) {
    Text(
        text = text,
        modifier = modifier.fillMaxWidth().padding(top = 8.dp, bottom = 2.dp, start = 10.dp, end = 10.dp),
        color = SpotfurryColors.TextSecondary,
        fontSize = 11.sp,
        fontWeight = FontWeight.SemiBold,
        textAlign = TextAlign.Center,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis
    )
}

@Composable
internal fun TransformingLazyColumnItemScope.MenuTile(
    title: String,
    subtitle: String? = null,
    icon: ImageVector? = null,
    tone: TileTone = TileTone.DEFAULT,
    onClick: () -> Unit,
    transformationSpec: TransformationSpec
) {
    val foreground = when (tone) {
        TileTone.PRIMARY -> SpotfurryColors.Emerald
        TileTone.DANGER -> SpotfurryColors.Danger
        TileTone.INFO -> SpotfurryColors.InfoBlue
        TileTone.SUBTLE -> SpotfurryColors.TextSecondary
        TileTone.DEFAULT -> SpotfurryColors.TextPrimary
    }
    Chip(
        label = title, secondaryLabel = subtitle?.takeIf(String::isNotBlank),
        onClick = onClick, icon = icon?.asPaintable(),
        modifier = Modifier.fillMaxWidth().transformedHeight(this, transformationSpec),
        colors = ChipDefaults.chipColors(
            backgroundColor = Color.Transparent, contentColor = foreground,
            secondaryContentColor = SpotfurryColors.TextSecondary, iconColor = foreground
        )
    )
}

/**
 * Distinct non-clickable info / status card with subtle border and optional accent indicator dot.
 */
@Composable
internal fun InfoBanner(
    title: String,
    body: String,
    tone: BannerTone = BannerTone.NEUTRAL,
    badge: String? = null,
    modifier: Modifier = Modifier
) {
    val bgColor =
        when (tone) {
            BannerTone.SUCCESS -> Color(0xFF0E2116)
            BannerTone.WARNING -> SpotfurryColors.AmberContainer
            BannerTone.ERROR -> SpotfurryColors.DangerContainer
            BannerTone.NEUTRAL -> SpotfurryColors.SurfaceLow
        }
    val accentColor =
        when (tone) {
            BannerTone.SUCCESS -> SpotfurryColors.Emerald
            BannerTone.WARNING -> SpotfurryColors.Amber
            BannerTone.ERROR -> SpotfurryColors.Danger
            BannerTone.NEUTRAL -> SpotfurryColors.TextSecondary
        }

    Column(
        modifier =
            modifier
                .fillMaxWidth()
                .semantics(mergeDescendants = true) {}
                .clip(RoundedCornerShape(18.dp))
                .background(bgColor)
                .border(1.dp, accentColor.copy(alpha = 0.28f), RoundedCornerShape(18.dp))
                .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(3.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Box(modifier = Modifier.size(7.dp).clip(CircleShape).background(accentColor))
            Text(
                text = title,
                color = SpotfurryColors.TextPrimary,
                fontSize = 13.sp,
                lineHeight = 16.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )
            if (!badge.isNullOrBlank()) {
                Text(
                    text = badge,
                    color = accentColor,
                    fontSize = 10.sp,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1
                )
            }
        }
        if (body.isNotBlank()) {
            Text(
                text = body,
                color = SpotfurryColors.TextSecondary,
                fontSize = 11.5.sp,
                lineHeight = 15.sp
            )
        }
    }
}

/**
 * Unified OLED-friendly QR pairing block used across Spotify pairing screens.
 */
@Composable
internal fun QrPairingCard(
    qrContent: String,
    codeLabel: String,
    caption: String,
    contentDescription: String,
    modifier: Modifier = Modifier
) {
    Column(
        modifier = modifier.fillMaxWidth().padding(vertical = 2.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        Box(
            modifier =
                Modifier
                    .clip(RoundedCornerShape(12.dp))
                    .background(Color.White)
                    .padding(7.dp),
            contentAlignment = Alignment.Center
        ) {
            QrCodeImage(
                content = qrContent,
                contentDescription = contentDescription,
                modifier = Modifier.size(118.dp)
            )
        }
        Text(
            text = codeLabel,
            fontSize = 13.sp,
            fontWeight = FontWeight.Bold,
            color = SpotfurryColors.EmeraldSoft,
            textAlign = TextAlign.Center,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
        Text(
            text = caption,
            fontSize = 11.sp,
            lineHeight = 14.sp,
            color = SpotfurryColors.TextSecondary,
            textAlign = TextAlign.Center
        )
    }
}

@Composable
internal fun TransformingLazyColumnItemScope.ActionRowButton(
    label: String,
    detail: String,
    onClick: () -> Unit,
    transformationSpec: TransformationSpec
) {
    MenuTile(
        title = label,
        subtitle = detail,
        onClick = onClick,
        transformationSpec = transformationSpec
    )
}

@Composable
internal fun TransformingLazyColumnItemScope.TrackCard(
    title: String,
    body: String,
    onClick: (() -> Unit)? = null,
    transformationSpec: TransformationSpec
) {
    if (onClick == null) {
        InfoBanner(title = title, body = body)
        return
    }
    TitleCard(
        title = { Text(title, maxLines = 1, overflow = TextOverflow.Ellipsis) },
        onClick = onClick,
        modifier =
            Modifier
                .fillMaxWidth()
                .transformedHeight(this, transformationSpec),
        transformation = surfaceTransformation(transformationSpec)
    ) {
        Text(body, style = MaterialTheme.typography.bodySmall)
    }
}

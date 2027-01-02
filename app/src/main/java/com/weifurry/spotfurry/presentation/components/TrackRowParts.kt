@file:OptIn(com.google.android.horologist.annotations.ExperimentalHorologistApi::class)

package com.weifurry.spotfurry.presentation.components

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.QueueMusic
import androidx.compose.runtime.Composable
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.wear.compose.material3.RevealValue
import androidx.wear.compose.material3.SwipeToReveal
import androidx.wear.compose.material3.Text
import androidx.wear.compose.material3.rememberRevealState
import com.google.android.horologist.compose.material.Icon
import com.google.android.horologist.images.base.paintable.ImageVectorPaintable.Companion.asPaintable
import com.weifurry.spotfurry.presentation.theme.SpotfurryColors
import kotlinx.coroutines.launch

/**
 * Compact Spotify-style Explicit ("E") badge rendered inline before the artist subtitle.
 */
@Composable
internal fun TrackSubtitleRow(
    text: String,
    explicit: Boolean,
    color: Color = SpotfurryColors.TextSecondary,
    modifier: Modifier = Modifier
) {
    Row(
        modifier = modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        if (explicit) {
            Box(
                modifier = Modifier
                    .size(13.dp)
                    .clip(RoundedCornerShape(2.5.dp))
                    .background(SpotfurryColors.TextSecondary)
                    .semantics { contentDescription = "露骨内容" },
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = "E",
                    color = Color.Black,
                    fontSize = 8.5.sp,
                    fontWeight = FontWeight.Black,
                    lineHeight = 9.sp,
                    maxLines = 1
                )
            }
        }
        Text(
            text = text,
            color = color,
            fontSize = 12.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

/**
 * Wraps a playable track row in Wear Compose Material 3 SwipeToReveal so swiping left reveals
 * an "Add to Queue" action (matching official Wear OS Spotify).
 */
@Composable
internal fun SwipeToQueueRow(
    enabled: Boolean,
    onEnqueue: () -> Unit,
    content: @Composable () -> Unit
) {
    if (!enabled) {
        content()
        return
    }
    val revealState = rememberRevealState()
    val scope = rememberCoroutineScope()
    val haptics = LocalHapticFeedback.current
    fun trigger() {
        haptics.performHapticFeedback(HapticFeedbackType.LongPress)
        onEnqueue()
        scope.launch {
            runCatching { revealState.animateTo(RevealValue.Covered) }
        }
    }
    SwipeToReveal(
        primaryAction = {
            PrimaryActionButton(
                onClick = ::trigger,
                icon = {
                    Icon(
                        Icons.AutoMirrored.Filled.QueueMusic.asPaintable(),
                        contentDescription = "加入队列",
                        modifier = Modifier.size(22.dp),
                        tint = Color.Black
                    )
                },
                text = { Text("队列") },
                containerColor = SpotfurryColors.Emerald,
                contentColor = Color.Black
            )
        },
        onSwipePrimaryAction = ::trigger,
        revealState = revealState,
        content = content
    )
}

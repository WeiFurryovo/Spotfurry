package com.weifurry.spotfurry.presentation.components

import androidx.compose.foundation.background
import androidx.compose.foundation.basicMarquee
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.wear.compose.material3.Icon
import androidx.wear.compose.material3.ScreenScaffold
import androidx.wear.compose.material3.Text
import com.weifurry.spotfurry.presentation.theme.SpotfurryColors as Colors

internal data class PlayerAction(
    val icon: ImageVector,
    val label: String,
    val enabled: Boolean = true,
    val click: () -> Unit
)

/** A shared, stateless Wear player. Callers own the session, progress and available commands. */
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
    timeLabel: String,
    onVolume: (() -> Unit)?,
    onMore: () -> Unit
) {
    ScreenScaffold { _ ->
        BoxWithConstraints(Modifier.fillMaxSize().background(Colors.OledBlack), contentAlignment = Alignment.Center) {
            val layout = PlayerLayout(maxWidth.value, maxHeight.value)
            val size = layout.diameter.dp
            val radius = with(LocalDensity.current) { size.toPx() }
            Column(
                Modifier.size(size).background(
                    Brush.radialGradient(
                        listOf(Color(0xFF103D28), Color(0xFF06130E), Colors.OledBlack),
                        center = Offset(radius * .50f, radius * .43f), radius = radius * .57f
                    ), CircleShape
                ),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                PlayerHeading(title, subtitle, header, layout)
                Row(Modifier.fillMaxWidth().height(layout.ring.dp), verticalAlignment = Alignment.CenterVertically) {
                    val side = minOf(if (layout.large) 50f else 44f, (layout.diameter - layout.ring) / 2f - 8f)
                    PlayerKey(previous, Modifier.weight(1f).fillMaxHeight(), side, if (layout.large) 56f else 46f, if (layout.large) 27f else 23f)
                    Box(Modifier.size(layout.ring.dp), contentAlignment = Alignment.Center) {
                        if (progress != null && progress.isFinite()) {
                            ProgressRing(progress, Modifier.fillMaxSize(), layout.stroke.dp)
                        }
                        PlayerKey(
                            primary, Modifier.fillMaxSize().semantics { stateDescription = timeLabel },
                            layout.button, layout.button, layout.icon, main = true
                        )
                    }
                    PlayerKey(next, Modifier.weight(1f).fillMaxHeight(), side, if (layout.large) 56f else 46f, if (layout.large) 27f else 23f)
                }
                val volume = onVolume?.let { PlayerAction(Icons.AutoMirrored.Filled.VolumeUp, "音量", click = it) }
                val more = PlayerAction(Icons.Filled.MoreVert, "更多操作", click = onMore)
                val actions = if (layout.large && volume != null) listOf(shortcut, volume, more) else listOf(volume ?: shortcut, more)
                Row(Modifier.width(layout.actionWidth.dp).weight(1f)) {
                    actions.forEachIndexed { i, action ->
                        // Lower only the middle glyph. Adjacent touch areas still fill the row.
                        PlayerKey(
                            action, Modifier.weight(1f).fillMaxHeight(), layout.utilityWidth,
                            layout.utilityHeight, 20f, utility = true,
                            offsetY = layout.utilityOffset(actions.size, i).dp
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun PlayerHeading(title: String, subtitle: String, header: PlayerAction, layout: PlayerLayout) {
    val density = LocalDensity.current
    val maxWidthPx = with(density) { layout.titleWidth.dp.roundToPx() }
    var scrolling by remember(title, maxWidthPx) { mutableStateOf(false) }
    val height = layout.textHeight
    // Respect the user's font scale until the lines would collide with the transport row.
    val font = minOf(if (layout.large) 17f else 15f, height * .45f / density.fontScale)
    val secondary = minOf(if (layout.large) 13f else 12f, height * .36f / density.fontScale)
    Column(
        Modifier.width(layout.subtitleWidth.dp).height(layout.section.dp)
            .clickable(role = Role.Button, onClickLabel = header.label, onClick = header.click)
            .padding(top = layout.titleTop.dp, bottom = 2.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        Text(
            text = title,
            modifier = Modifier.width(layout.titleWidth.dp)
                .then(if (scrolling) Modifier.marqueeFades() else Modifier)
                .basicMarquee(iterations = 2, initialDelayMillis = 1600, velocity = 26.dp)
                .onSizeChanged { scrolling = it.width > maxWidthPx },
            color = Colors.TextPrimary, textAlign = TextAlign.Center, maxLines = 1, softWrap = false,
            fontWeight = FontWeight.SemiBold, fontSize = font.sp, lineHeight = (font * 1.2f).sp
        )
        Row(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(header.icon, null, tint = Colors.EmeraldSoft, modifier = Modifier.size(secondary.dp))
            Text(subtitle, color = Color(0xFFC1D2C8), maxLines = 1, overflow = TextOverflow.Ellipsis,
                fontSize = secondary.sp, lineHeight = (secondary * 1.2f).sp)
        }
    }
}

private fun Modifier.marqueeFades() = graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }
    .drawWithContent {
        drawContent()
        val edge = (8.dp.toPx() / size.width.coerceAtLeast(1f)).coerceAtMost(.5f)
        drawRect(Brush.horizontalGradient(0f to Color.Transparent, edge to Color.Black,
            1f - edge to Color.Black, 1f to Color.Transparent), blendMode = BlendMode.DstIn)
    }

@Composable
internal fun PlayerKey(
    action: PlayerAction,
    modifier: Modifier,
    width: Float,
    height: Float,
    iconSize: Float,
    main: Boolean = false,
    utility: Boolean = false,
    offsetY: androidx.compose.ui.unit.Dp = 0.dp
) {
    val fill = when {
        main -> Colors.Emerald
        utility -> Color(0xFF1B2922)
        else -> Color(0xFF204832)
    }
    val shape = if (main) CircleShape else RoundedCornerShape(50)
    Box(modifier.alpha(if (action.enabled) 1f else .36f)
        .clickable(enabled = action.enabled, role = Role.Button, onClick = action.click),
        contentAlignment = Alignment.Center) {
        Box(Modifier.offset(y = offsetY).size(width.dp, height.dp).clip(shape).background(fill),
            contentAlignment = Alignment.Center) {
            Icon(action.icon, action.label, tint = if (main) Color(0xFF00210C) else Colors.TextPrimary,
                modifier = Modifier.size(iconSize.dp))
        }
    }
}

package com.weifurry.spotfurry.presentation.components

import android.media.AudioManager
import android.os.Build
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.rotary.onRotaryScrollEvent
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.unit.dp
import com.weifurry.spotfurry.presentation.theme.SpotfurryColors
import kotlin.math.abs

internal data class LocalRotaryVolumeState(
    val fraction: Float?,
    val step: (Int) -> Unit
)

/** Reads and adjusts local STREAM_MUSIC cleanly for rotary crown control on Player / Cover. */
@Composable
internal fun rememberLocalRotaryVolume(enabled: Boolean): LocalRotaryVolumeState {
    val context = LocalContext.current.applicationContext
    val manager = remember(context) { context.getSystemService(AudioManager::class.java) }
    val stream = AudioManager.STREAM_MUSIC
    var fraction by remember { mutableStateOf<Float?>(null) }

    fun refresh(): Float? {
        val level = try {
            if (manager == null || manager.isVolumeFixed) null
            else volumeLevel(
                current = manager.getStreamVolume(stream),
                max = manager.getStreamMaxVolume(stream),
                min = if (Build.VERSION.SDK_INT >= 28) manager.getStreamMinVolume(stream) else 0
            )
        } catch (_: SecurityException) {
            null
        }
        return level?.fraction?.coerceIn(0f, 1f).also { fraction = it }
    }

    LaunchedEffect(enabled) {
        if (enabled) refresh()
    }

    return remember(manager, fraction) {
        LocalRotaryVolumeState(
            fraction = fraction,
            step = { direction ->
                if (manager != null) {
                    val adjust = if (direction > 0) AudioManager.ADJUST_RAISE else AudioManager.ADJUST_LOWER
                    runCatching { manager.adjustStreamVolume(stream, adjust, 0) }
                    refresh()
                }
            }
        )
    }
}

/**
 * Pure rotary scroll accumulator that maps smooth Wear OS crown/bezel deltas into discrete
 * +1 / -1 volume steps without double-firing or accumulating drift on direction reversal.
 */
internal class RotaryVolumeAccumulator(
    private val thresholdPx: Float = 36f
) {
    private var accumulated = 0f

    /** Positive vertical scroll on Wear OS rotary input increases volume; negative decreases. */
    fun onDelta(deltaPx: Float): Int {
        if (!deltaPx.isFinite() || deltaPx == 0f) return 0
        // Reset residual accumulation when user reverses crown direction for snappy response.
        if ((accumulated > 0f && deltaPx < 0f) || (accumulated < 0f && deltaPx > 0f)) {
            accumulated = 0f
        }
        accumulated += deltaPx
        if (abs(accumulated) < thresholdPx) return 0
        val direction = if (accumulated > 0f) 1 else -1
        accumulated -= direction * thresholdPx
        // Clamp any giant single event to at most one step per rotary frame.
        if (abs(accumulated) >= thresholdPx) accumulated = 0f
        return direction
    }

    fun reset() {
        accumulated = 0f
    }
}

/**
 * Captures Wear OS rotary crown/bezel input on non-scrolling media surfaces (Player, Cover, Volume)
 * to adjust volume with crisp haptic detent feedback.
 */
internal fun Modifier.rotaryVolumeControl(
    enabled: Boolean,
    onStep: (Int) -> Unit
): Modifier = composed {
    val focusRequester = remember { FocusRequester() }
    val accumulator = remember { RotaryVolumeAccumulator() }
    val haptics = LocalHapticFeedback.current
    val latestEnabled = rememberUpdatedState(enabled)
    val latestStep = rememberUpdatedState(onStep)

    LaunchedEffect(enabled) {
        accumulator.reset()
        if (enabled) {
            runCatching { focusRequester.requestFocus() }
        }
    }

    this
        .onRotaryScrollEvent { event ->
            if (!latestEnabled.value) return@onRotaryScrollEvent false
            // Standard Wear OS rotary convention: clockwise (positive verticalScrollPixels) raises volume.
            val delta = event.verticalScrollPixels
            val step = accumulator.onDelta(delta)
            if (step != 0) {
                haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                latestStep.value(step)
            }
            true
        }
        .focusRequester(focusRequester)
        .focusable(enabled)
}

/**
 * Right-edge curved emerald volume arc shown transiently while turning the crown on Player / Cover.
 * Follows Wear OS Media Controls volume indicator conventions.
 */
@Composable
internal fun RotaryVolumeArcOverlay(
    visible: Boolean,
    fraction: Float?,
    modifier: Modifier = Modifier
) {
    AnimatedVisibility(
        visible = visible && fraction != null,
        enter = fadeIn(),
        exit = fadeOut(),
        modifier = modifier.fillMaxSize()
    ) {
        val ratio = (fraction ?: 0f).coerceIn(0f, 1f)
        Box(Modifier.fillMaxSize()) {
            Canvas(Modifier.fillMaxSize()) {
                val stroke = 4.dp.toPx()
                val inset = 5.dp.toPx()
                val arcSize = Size(size.width - inset * 2f, size.height - inset * 2f)
                val topLeft = Offset(inset, inset)
                val totalSweep = 52f
                val startAngle = -totalSweep / 2f
                // Background track on right bezel (-26° to +26°)
                drawArc(
                    color = Color.White.copy(alpha = 0.22f),
                    startAngle = startAngle,
                    sweepAngle = totalSweep,
                    useCenter = false,
                    topLeft = topLeft,
                    size = arcSize,
                    style = Stroke(width = stroke, cap = StrokeCap.Round)
                )
                // Active fill growing upward from bottom of right arc (+26° sweeping counterclockwise)
                val fillSweep = (totalSweep * ratio).coerceAtLeast(if (ratio > 0f) 4f else 0f)
                if (fillSweep > 0f) {
                    drawArc(
                        color = SpotfurryColors.Emerald,
                        startAngle = startAngle + totalSweep - fillSweep,
                        sweepAngle = fillSweep,
                        useCenter = false,
                        topLeft = topLeft,
                        size = arcSize,
                        style = Stroke(width = stroke, cap = StrokeCap.Round)
                    )
                }
            }
        }
    }
}

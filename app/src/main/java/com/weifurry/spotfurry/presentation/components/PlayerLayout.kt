package com.weifurry.spotfurry.presentation.components

/** Wear media controls, expressed in dp. Use the available square, never the display's pixels. */
internal class PlayerLayout(width: Float, height: Float) {
    val diameter = minOf(width, height, 280f)
    val large = diameter >= 225f
    val ring = if (large) 80f else 64f
    val button = if (large) 62f else 54f
    val progressButton = if (large) 70f else 60f
    val threeActions = diameter >= 192f
    val icon = if (large) 32f else 26f
    val stroke = if (large) 4f else 3f
    val section = (diameter - ring) / 2f
    val sideIcon = if (large) 40f else 34f
    val actionWidth = diameter * (if (threeActions) .78f else .708f)
    val utilityWidth = if (diameter < 180f) 36f else 44f
    val utilityHeight = 32f
    fun buttonPadding(playing: Boolean) = (ring - if (playing) progressButton else button) / 2f

    fun utilityOffset(count: Int, index: Int): Float {
        val center = if (count == 2) .40f else if (index == 1) .56f else .32f
        return (center - .5f) * section
    }
}

internal fun playbackFraction(positionMs: Long, durationMs: Long): Float? =
    if (durationMs <= 0L) null else positionMs.coerceIn(0L, durationMs).toFloat() / durationMs

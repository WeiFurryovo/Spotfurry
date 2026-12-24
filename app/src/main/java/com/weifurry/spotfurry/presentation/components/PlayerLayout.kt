package com.weifurry.spotfurry.presentation.components

/** Wear media controls, expressed in dp. Use the available square, never the display's pixels. */
internal class PlayerLayout(width: Float, height: Float) {
    val diameter = minOf(width, height, 280f)
    val large = diameter >= 225f
    val ring = if (large) 80f else 64f
    val button = if (large) 70f else 54f
    val icon = if (large) 32f else 26f
    val stroke = if (large) 4f else 3f
    val section = (diameter - ring) / 2f
    val titleTop = diameter * (if (large) .132f else .12f)
    val titleWidth = diameter * .648f
    val subtitleWidth = diameter * (if (large) .71f else .75f)
    val actionWidth = diameter * (if (large) .78f else .708f)
    val utilityWidth = if (diameter < 180f) 36f else 44f
    val utilityHeight = 32f
    fun utilityOffset(count: Int, index: Int): Float {
        val center = if (count == 2) .40f else if (index == 1) .56f else .32f
        return (center - .5f) * section
    }
    val textHeight = (section - titleTop - 2f).coerceAtLeast(22f)
}

internal fun playbackFraction(positionMs: Long, durationMs: Long): Float? =
    if (durationMs <= 0L) null else positionMs.coerceIn(0L, durationMs).toFloat() / durationMs

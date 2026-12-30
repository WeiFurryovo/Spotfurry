package com.weifurry.spotfurry.audio

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Timeline
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.LoadControl
import androidx.media3.exoplayer.analytics.PlayerId
import androidx.media3.exoplayer.upstream.DefaultAllocator

// This is buffered *media*, not a wall-clock delay. Rebuffer and seek keep the normal policy.
internal fun canStartContinuation(bufferedUs: Long, speed: Float, rebuffering: Boolean): Boolean =
    !rebuffering && speed == 1f && bufferedUs >= 500_000L

/** Same streaming/local pairs as the service's previous builder. Only an approved automatic
 * replacement may start with less buffered audio. Media3 still owns readiness and loading. */
@OptIn(UnstableApi::class)
internal class ContinuationLoadControl : DefaultLoadControl(
    DefaultAllocator(true, C.DEFAULT_BUFFER_SEGMENT_SIZE),
    5_000, DEFAULT_MIN_BUFFER_FOR_LOCAL_PLAYBACK_MS,
    16_000, DEFAULT_MAX_BUFFER_FOR_LOCAL_PLAYBACK_MS,
    1_500, DEFAULT_BUFFER_FOR_PLAYBACK_FOR_LOCAL_PLAYBACK_MS,
    2_500, DEFAULT_BUFFER_FOR_PLAYBACK_AFTER_REBUFFER_FOR_LOCAL_PLAYBACK_MS,
    3 * 1024 * 1024, DEFAULT_PRIORITIZE_TIME_OVER_SIZE_THRESHOLDS,
    DEFAULT_PRIORITIZE_TIME_OVER_SIZE_THRESHOLDS_FOR_LOCAL_PLAYBACK, 0, false,
    // One short audio prefix only. This is the allocator's target, not a hard heap limit.
    mapOf(PlayerId.PRELOAD.name to 512 * 1024)
) {
    // The application looper arms this for a unique service media ID, never a catalog ID.
    @Volatile var startingItem: String? = null
    private val window = Timeline.Window()

    override fun shouldStartPlayback(parameters: LoadControl.Parameters): Boolean {
        if (super.shouldStartPlayback(parameters)) return true
        val expected = startingItem ?: return false
        if (!canStartContinuation(parameters.bufferedDurationUs, parameters.playbackSpeed, parameters.rebuffering)) return false
        val timeline = parameters.timeline
        if (timeline.windowCount != 1) return false
        val item = timeline.getWindow(0, window).mediaItem
        return item.mediaId == expected && startingItem == expected
    }
}

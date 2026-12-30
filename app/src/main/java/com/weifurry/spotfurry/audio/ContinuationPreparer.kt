package com.weifurry.spotfurry.audio

import android.os.Handler
import androidx.annotation.OptIn
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.preload.DefaultPreloadManager
import androidx.media3.exoplayer.source.preload.PreloadException
import androidx.media3.exoplayer.source.preload.PreloadManagerListener
import com.weifurry.spotfurry.playback.WatchAhead
import com.weifurry.spotfurry.playback.WatchQueueController
import com.weifurry.spotfurry.stream.SessionMediaSource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

@OptIn(UnstableApi::class)
internal class PreparedItem(val target: WatchAhead, val source: SessionMediaSource, val media: MediaSource)

/** Only the actual validated automatic START may put a prepared item on the timeline. */
@OptIn(UnstableApi::class)
internal class ContinuationPreparer(
    private val player: ExoPlayer,
    private val handler: Handler,
    private val queue: WatchQueueController,
    private val builder: DefaultPreloadManager.Builder,
    private val safe: (WatchAhead) -> Boolean,
    private val create: (WatchAhead) -> SessionMediaSource,
    private val mediaFor: (SessionMediaSource) -> MediaSource
) : Player.Listener, PreloadManagerListener {
    private var manager: DefaultPreloadManager? = null
    private val pending = AheadSlot<WatchAhead, PreparedItem> { item ->
        detach(item)
        item.source.close()
    }
    private val wake = Runnable { schedule() }
    private var closed = false
    private val observer = CoroutineScope(Dispatchers.Main.immediate).launch {
        queue.ahead.collect { schedule() }
    }

    init { player.addListener(this) }

    override fun onEvents(player: Player, events: Player.Events) {
        if (events.containsAny(Player.EVENT_IS_PLAYING_CHANGED, Player.EVENT_TIMELINE_CHANGED,
                Player.EVENT_POSITION_DISCONTINUITY, Player.EVENT_PLAYBACK_PARAMETERS_CHANGED,
                Player.EVENT_PLAYBACK_STATE_CHANGED, Player.EVENT_IS_LOADING_CHANGED)) schedule()
    }

    private fun schedule() {
        handler.removeCallbacks(wake)
        if (closed) return
        val target = queue.ahead.value
        if (target == null || !pending.matches(target)) pending.clear()
        if (target == null || queue.ending(target.owner)) return
        if (player.playbackState == Player.STATE_ENDED) return // retain until the terminal decision
        if (!player.isPlaying || player.playerError != null || !queue.owns(target.owner)) {
            pending.clear()
            return
        }
        val duration = player.duration.takeIf { it > 0 }
            ?: queue.view.value?.takeIf { it.session == target.owner }?.current?.song?.durationMs?.toLong()
            ?: return
        val position = player.currentPosition
        val delay = aheadDelayMs(duration, position, player.playbackParameters.speed) ?: return
        if (delay > 0) {
            pending.clear() // seek out of window
            handler.postDelayed(wake, delay)
            return
        }
        if (pending.matches(target)) return
        if (player.isLoading && player.totalBufferedDuration < minOf(2_000L, duration - position)) {
            handler.postDelayed(wake, 500L)
            return
        }
        prepare(target)
    }

    private fun prepare(target: WatchAhead) {
        var source: SessionMediaSource? = null
        var added: MediaItem? = null
        try {
            if (!safe(target) || !queue.mayPrepare(target)) return
            val loader = manager ?: builder.build().also {
                manager = it
                it.setCurrentPlayingIndex(0)
                it.addListener(this)
            }
            val session = create(target)
            source = session
            val media = mediaFor(session)
            if (!player.isPlaying || !safe(target) || !queue.mayPrepare(target)) return
            added = media.mediaItem
            loader.add(media, 1)
            val prepared = checkNotNull(loader.getMediaSource(media.mediaItem))
            pending.begin(target, PreparedItem(target, session, prepared))
            source = null
            added = null
            loader.invalidate()
        } catch (_: Exception) {
            // Never stop the audible track for an optional preparation error.
            if (queue.ahead.value === target) pending.failed(target)
        } finally {
            added?.let { item -> runCatching { manager?.remove(item) } }
            source?.close()
        }
    }

    override fun onCompleted(mediaItem: MediaItem) {
        val item = pending.value ?: return
        if (mediaItem.mediaId != item.source.mediaId) return
        if (queue.ahead.value !== item.target || !queue.owns(item.target.owner)) pending.clear()
        else pending.completed(item)
    }

    override fun onError(exception: PreloadException) {
        val item = pending.value ?: return
        if (exception.mediaItem.mediaId == item.source.mediaId) pending.failed(item.target)
    }

    fun take(target: WatchAhead?): AheadPick<PreparedItem> {
        handler.removeCallbacks(wake)
        return pending.take(target)
    }

    // Keep the wrapper registered until the player has acquired the period.
    fun detach(item: PreparedItem) {
        runCatching { manager?.remove(item.media.mediaItem) }
    }

    fun close() {
        closed = true
        observer.cancel()
        handler.removeCallbacks(wake)
        player.removeListener(this)
        pending.clear()
        manager?.removeListener(this)
        manager?.release()
        manager = null
    }
}

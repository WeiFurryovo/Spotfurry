package com.weifurry.spotfurry.playback

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** The activity never constructs an engine just to discover a session. All operations run on main. */
internal enum class WatchSource(val label: String) {
    SAMPLE("本地试听"),
    DOCUMENT("本地文件"),
    WIDEVINE("Widevine 文件测试"),
    ONLINE("在线音频"),
    PLAYPLAY("Spotify · PlayPlay")
}

internal enum class WatchPhase(val label: String) {
    WAITING("准备中"), PLAYING("播放中"), PAUSED("已暂停")
}

internal data class WatchTrack(
    val phase: WatchPhase,
    val title: String,
    val artist: String,
    val positionMs: Long,
    val durationMs: Long,
    // In-memory catalog identity for highlighting. Never use a title match as a write target.
    val catalogTrackId: String? = null
)

internal data class ActivePlayback(val id: Long, val source: WatchSource, val track: WatchTrack)

internal class PlaybackCoordinator(
    queueScope: kotlinx.coroutines.CoroutineScope = kotlinx.coroutines.CoroutineScope(
        kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Main
    )
) {
    val queue = WatchQueueController(this, queueScope)
    private val state = MutableStateFlow<ActivePlayback?>(null)
    val active = state.asStateFlow()
    private var serial = 0L
    // One START can only claim the very next publication, even on a repeated catalog ID.
    internal val nextSessionId: Long get() = serial + 1L
    private var owner: Publisher? = null
    // A watch session can begin and end before a network request finishes.
    val remoteEpoch: Long? get() = if (owner == null) serial else null

    /** Keep the service reference only while it owns a live session. Never publish account data. */
    inner class Publisher(
        private val source: WatchSource,
        internal val stop: () -> Unit,
        internal val pause: () -> Unit,
        internal val resume: () -> Unit = {}
    ) {
        private var closed = false
        private var running = false
        private var session = 0L
        val liveId: Long? get() = session.takeIf { !closed && running && owner === this }

        fun update(track: WatchTrack?) {
            if (closed) return
            if (track == null) {
                running = false
                if (owner === this) {
                    owner = null
                    state.value = null
                    queue.published(null)
                }
                return
            }
            if (!running) {
                // Only a new session may take over. Do this before stop() re-enters update(null).
                val prior = owner
                owner = this
                running = true
                session = ++serial
                if (prior !== this) prior?.stop?.invoke()
            }
            if (owner !== this || closed || !running) return
            val duration = track.durationMs.coerceAtLeast(0L)
            val position = track.positionMs.coerceAtLeast(0L).let { if (duration == 0L) it else minOf(duration, it) }
            state.value = ActivePlayback(session, source, track.copy(durationMs = duration, positionMs = position))
            queue.published(state.value)
        }

        fun close() {
            update(null)
            closed = true
        }
    }

    fun stop(id: Long) {
        if (state.value?.id == id) owner?.stop?.invoke()
    }

    fun pause(id: Long) {
        val current = state.value ?: return
        if (current.id != id) return
        if (current.track.phase == WatchPhase.PLAYING ||
            ((current.source == WatchSource.WIDEVINE ||
                current.source == WatchSource.ONLINE ||
                current.source == WatchSource.PLAYPLAY) &&
                current.track.phase == WatchPhase.WAITING)
        ) owner?.pause?.invoke()
    }

    fun resume(id: Long) {
        val current = state.value ?: return
        if (current.id == id && current.track.phase == WatchPhase.PAUSED) {
            owner?.resume?.invoke()
        }
    }
}

internal val watchPlayback = PlaybackCoordinator()

internal enum class HomeSource { WATCH, REMOTE, DEMO, EMPTY }

internal data class PlaybackPlan(val source: HomeSource, val pollRemote: Boolean, val tickDemo: Boolean)

internal fun playbackPlan(
    watchActive: Boolean,
    remoteSelected: Boolean,
    demoSelected: Boolean,
    transportVisible: Boolean,
    interactive: Boolean
): PlaybackPlan {
    val source = when {
        watchActive -> HomeSource.WATCH
        remoteSelected -> HomeSource.REMOTE
        demoSelected -> HomeSource.DEMO
        else -> HomeSource.EMPTY
    }
    val visible = transportVisible && interactive
    return PlaybackPlan(source, visible && source == HomeSource.REMOTE, visible && source == HomeSource.DEMO)
}

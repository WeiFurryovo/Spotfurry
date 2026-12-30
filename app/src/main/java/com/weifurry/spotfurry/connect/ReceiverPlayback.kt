package com.weifurry.spotfurry.connect

import com.weifurry.spotfurry.data.spotify.LibraryOrigin
import com.weifurry.spotfurry.playback.PlaybackCoordinator
import com.weifurry.spotfurry.playback.WatchPhase
import com.weifurry.spotfurry.playback.WatchQueueLease
import com.weifurry.spotfurry.playback.WatchSource
import com.weifurry.spotfurry.presentation.model.RepeatMode

/** Service-only port. There is deliberately no open, URI playback, transfer or volume operation. */
internal interface ReceiverPlayback {
    fun snapshot(): ReceiverState?
    fun execute(session: Long, action: ReceiverAction, valid: () -> Boolean = { true }): Boolean
}

/** All checks and commands run on the service's main looper, never on the Dealer reader. */
internal class WatchReceiverPlayback(
    private val hub: PlaybackCoordinator,
    private val lease: WatchQueueLease,
    private val current: () -> Boolean,
    private val owner: () -> Long?,
    private val position: () -> Long?,
    private val advancing: () -> Boolean,
    private val safeOutput: () -> Boolean,
    private val resume: (Long) -> Boolean
) : ReceiverPlayback {
    override fun snapshot(): ReceiverState? {
        if (lease.owner.origin != LibraryOrigin.LOCAL || !current() || hub.queue.connectLease.value !== lease) return null
        val active = hub.active.value ?: return null
        val queue = hub.queue.view.value ?: return null
        val song = queue.current.song
        if (active.source != WatchSource.PLAYPLAY || owner() != active.id || active.id != queue.session ||
            !hub.queue.owns(active.id) || active.track.catalogTrackId != song.id || !song.playable) return null
        val phase = if (active.track.phase == WatchPhase.PLAYING && !advancing()) WatchPhase.WAITING
            else active.track.phase
        return ReceiverState(active.id, song, phase,
            if (phase == WatchPhase.PAUSED) active.track.positionMs else position() ?: active.track.positionMs,
            active.track.durationMs, queue.shuffle, queue.repeat, queue.canPrevious, queue.canNext,
            queue.busy, queue.upcoming.take(8).map { it.song })
    }

    override fun execute(session: Long, action: ReceiverAction, valid: () -> Boolean): Boolean {
        val state = snapshot()?.takeIf { it.session == session && valid() } ?: return false
        if (action == ReceiverAction.Pause) {
            if (state.phase == WatchPhase.PAUSED) return true
            hub.pause(session)
            return snapshot()?.let { it.session == session && it.phase == WatchPhase.PAUSED } == true
        }
        if (state.busy || state.phase == WatchPhase.WAITING || hub.queue.ending(session)) return false
        return when (action) {
            ReceiverAction.Pause -> false
            ReceiverAction.Resume -> state.phase == WatchPhase.PLAYING || (safeOutput() && resume(session))
            ReceiverAction.Next, ReceiverAction.Previous -> {
                val forward = action == ReceiverAction.Next
                // A skip would start audio from a paused queue. Require an explicit resume first.
                if (state.phase != WatchPhase.PLAYING || !safeOutput() ||
                    !(if (forward) state.canNext else state.canPrevious)) return false
                hub.queue.remoteMove(session, forward) {
                    valid() && current() && hub.queue.connectLease.value === lease &&
                        owner() == session && hub.active.value?.track?.phase == WatchPhase.PLAYING && safeOutput()
                }
                true // accepted; the next report still waits for a real publisher receipt
            }
            is ReceiverAction.Options -> {
                if (action.context == false && action.track == true) return false
                val mode = when {
                    action.context == false -> RepeatMode.Off
                    action.track == true -> RepeatMode.Track
                    action.context == true -> RepeatMode.Queue
                    action.track == false && state.repeat == RepeatMode.Track -> RepeatMode.Queue
                    else -> state.repeat
                }
                hub.queue.setOptions(session, action.shuffle ?: state.shuffle, mode)
            }
        }
    }
}

package com.weifurry.spotfurry.presentation.player

import com.weifurry.spotfurry.presentation.model.RepeatMode
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal sealed interface RemoteCommand {
    data class Play(val enabled: Boolean) : RemoteCommand
    data class Volume(val value: Int) : RemoteCommand
    data class Shuffle(val enabled: Boolean) : RemoteCommand
    data class Repeat(val value: RepeatMode) : RemoteCommand
    data object Next : RemoteCommand
    data object Previous : RemoteCommand
}

/** Main-thread only. Keep pending intent separate from confirmed Spotify snapshots. */
internal class RemoteCommandQueue(private val epoch: () -> Long? = { 0L }) {
    private var active: Batch? = null

    private var libraryGeneration: Int? = null

    fun isBusy(generation: Int) = active?.generation == generation || isStartingTrack(generation)
    fun isStartingTrack(generation: Int) = libraryGeneration == generation

    // A track can be selected even when the current view is a preview or a notice.
    // It must never queue behind another action or navigate after the detail closed.
    suspend fun startTrack(
        state: SpotfurryState,
        isCurrent: () -> Boolean,
        send: suspend () -> Result<Unit>,
        busy: () -> Unit,
        complete: (Result<Unit>) -> Unit
    ) {
        currentCoroutineContext().ensureActive()
        if (!isCurrent()) return
        val ticket = epoch() ?: return
        val generation = state.spotifyGeneration
        if (isBusy(generation)) return busy()
        libraryGeneration = generation
        state.invalidateSpotifyReads()
        try {
            val result = send()
            currentCoroutineContext().ensureActive()
            if (generation == state.spotifyGeneration && ticket == epoch() && isCurrent()) complete(result)
        } finally {
            if (libraryGeneration == generation) libraryGeneration = null
        }
    }

    private class Batch(val generation: Int, val ticket: Long, state: SpotfurryState) {
        val destination = state.remoteControlKey
        val pending = ArrayDeque<RemoteCommand>()
        var volume = state.volumePercent
        var shuffle = state.shuffleEnabled
        var repeat = state.repeatMode
        var playing = state.isPlaying
    }

    internal sealed interface Tap {
        data object PlayPause : Tap
        data object Shuffle : Tap
        data object Repeat : Tap
        data object Next : Tap
        data object Previous : Tap
        data class Volume(val delta: Int) : Tap
    }

    private fun Batch.add(tap: Tap): Boolean {
        if (pending.size >= 8) return false
        val command = when (tap) {
            Tap.PlayPause -> RemoteCommand.Play(!playing).also { playing = it.enabled }
            Tap.Shuffle -> RemoteCommand.Shuffle(!shuffle).also { shuffle = it.enabled }
            Tap.Repeat -> {
                repeat = repeat.nextMode()
                RemoteCommand.Repeat(repeat)
            }
            Tap.Next -> RemoteCommand.Next
            Tap.Previous -> RemoteCommand.Previous
            is Tap.Volume -> {
                val before = volume ?: return false
                val target = (before.toLong() + tap.delta).coerceIn(0, 100).toInt()
                if (target == before) return false
                volume = target
                RemoteCommand.Volume(target)
            }
        }
        // Consecutive volume taps describe one final level. Never collapse track skips.
        if (command is RemoteCommand.Volume && pending.lastOrNull() is RemoteCommand.Volume) {
            pending.removeLast()
        }
        pending.addLast(command)
        return true
    }

    suspend fun submit(
        state: SpotfurryState,
        tap: Tap,
        send: suspend (RemoteCommand) -> Result<Unit>,
        refresh: suspend () -> Unit,
        failure: (Throwable) -> Unit
    ) {
        val generation = state.spotifyGeneration
        if (!state.acceptsSpotifyResult(generation) || state.isSpotifyNotice || !state.controlAllowed || isStartingTrack(generation)) return
        val ticket = epoch() ?: return
        val running = active?.takeIf { it.generation == generation && it.ticket == ticket }
        val batch = running ?: Batch(generation, ticket, state)
        if (batch.destination != state.remoteControlKey || !batch.add(tap)) return
        state.invalidateSpotifyReads()
        if (running != null) return
        active = batch
        fun current() = active === batch && ticket == epoch() && batch.destination == state.remoteControlKey &&
            state.acceptsSpotifyResult(generation) && !state.isSpotifyNotice && state.controlAllowed
        try {
            while (current() && batch.pending.isNotEmpty()) {
                currentCoroutineContext().ensureActive()
                val result = send(batch.pending.removeFirst())
                currentCoroutineContext().ensureActive()
                if (!current()) return
                result.exceptionOrNull()?.let {
                    // Do not replay an ambiguous request or send later actions to a different device.
                    failure(it)
                    return
                }
                if (batch.pending.isEmpty()) refresh()
            }
        } finally {
            if (active === batch) active = null
        }
    }
}

internal fun RepeatMode.nextMode() = when (this) {
    RepeatMode.Off -> RepeatMode.Queue
    RepeatMode.Queue -> RepeatMode.Track
    RepeatMode.Track -> RepeatMode.Off
}

internal fun RemoteCommandQueue.Tap.description() = when (this) {
    RemoteCommandQueue.Tap.PlayPause -> "播放/暂停"
    RemoteCommandQueue.Tap.Next -> "下一首"
    RemoteCommandQueue.Tap.Previous -> "上一首"
    RemoteCommandQueue.Tap.Shuffle -> "随机播放"
    RemoteCommandQueue.Tap.Repeat -> "循环模式"
    is RemoteCommandQueue.Tap.Volume -> "音量"
}

internal fun RemoteCommandQueue.Tap.blockedBy(state: SpotfurryState): Boolean {
    if (state.isSpotifyPlayback && !state.controlAllowed) return true
    val blocked = state.disallowed
    return when (this) {
        RemoteCommandQueue.Tap.PlayPause -> (if (state.isPlaying) "pausing" else "resuming") in blocked
        RemoteCommandQueue.Tap.Next -> "skipping_next" in blocked
        RemoteCommandQueue.Tap.Previous -> "skipping_prev" in blocked
        RemoteCommandQueue.Tap.Shuffle -> "toggling_shuffle" in blocked
        RemoteCommandQueue.Tap.Repeat -> when (state.repeatMode.nextMode()) {
            RepeatMode.Track -> "toggling_repeat_track" in blocked
            RepeatMode.Queue -> "toggling_repeat_context" in blocked
            RepeatMode.Off -> "toggling_repeat_track" in blocked
        }
        is RemoteCommandQueue.Tap.Volume -> state.volumePercent == null
    }
}

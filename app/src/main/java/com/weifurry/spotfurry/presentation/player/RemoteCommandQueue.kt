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
internal class RemoteCommandQueue {
    private var active: Batch? = null

    fun isBusy(generation: Int) = active?.generation == generation

    private class Batch(val generation: Int, state: SpotfurryState) {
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
        if (!state.acceptsSpotifyResult(generation) || state.isSpotifyNotice) return
        val running = active?.takeIf { it.generation == generation }
        val batch = running ?: Batch(generation, state)
        if (!batch.add(tap)) return
        state.invalidateSpotifyReads()
        if (running != null) return
        active = batch
        fun current() = active === batch && state.acceptsSpotifyResult(generation) && !state.isSpotifyNotice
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

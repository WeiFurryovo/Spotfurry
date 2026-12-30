package com.weifurry.spotfurry.audio

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

internal val continuationProbe = ContinuationProbe { android.os.SystemClock.elapsedRealtime() }

/** Preparation outcome at handoff. Only READY means the prepared item was used. */
internal enum class AheadStatus { COLD, READY, LATE, FAILED }

/** Last automatic handoff in this process. No identifiers or media data. */
internal data class ContinuationTiming(
    val dispatchMs: Long,
    val prepareMs: Long,
    val outputMs: Long? = null,
    val ahead: AheadStatus = AheadStatus.COLD
) {
    val totalMs get() = dispatchMs + prepareMs + (outputMs ?: 0L)
}

/** Main looper. An explicit skip, an interrupted start, or a stale event is not a gap sample. */
internal class ContinuationProbe(private val now: () -> Long) {
    private class Attempt(val id: Long, val startMs: Long, val ahead: AheadStatus) {
        var playingMs: Long? = null
    }

    private var endMs: Long? = null
    private var attempt: Attempt? = null
    private val last = MutableStateFlow<ContinuationTiming?>(null)
    val latest = last.asStateFlow()

    fun ended() {
        cancel()
        endMs = now()
    }

    fun starting(id: Long, ahead: AheadStatus = AheadStatus.COLD) {
        if (endMs == null || attempt != null) return
        attempt = Attempt(id, now(), ahead)
    }

    fun playing(id: Long) {
        val current = attempt ?: return
        if (id != current.id || current.playingMs != null) return
        val end = endMs ?: return
        val ready = now()
        current.playingMs = ready
        last.value = ContinuationTiming(current.startMs - end, ready - current.startMs, ahead = current.ahead)
    }

    fun advancing(id: Long) {
        val current = attempt ?: return
        if (id != current.id) return
        val ready = current.playingMs ?: return
        val completed = last.value?.copy(outputMs = now() - ready)
        // A collector may start the next handoff synchronously when we publish.
        cancel()
        last.value = completed
    }

    fun cancel() {
        endMs = null
        attempt = null
    }
}

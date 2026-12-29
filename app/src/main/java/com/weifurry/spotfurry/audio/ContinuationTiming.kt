package com.weifurry.spotfurry.audio

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

internal val continuationProbe = ContinuationProbe { android.os.SystemClock.elapsedRealtime() }

/** Milliseconds only, last automatic handoff in this process. No identifiers or media data. */
internal data class ContinuationTiming(val dispatchMs: Long, val prepareMs: Long, val outputMs: Long? = null) {
    val totalMs get() = dispatchMs + prepareMs + (outputMs ?: 0L)
}

/** Main looper. An explicit skip, an interrupted start, or a stale event is not a gap sample. */
internal class ContinuationProbe(private val now: () -> Long) {
    private var endMs: Long? = null
    private var startMs: Long? = null
    private var playingMs: Long? = null
    private var attempt: Long? = null
    private val last = MutableStateFlow<ContinuationTiming?>(null)
    val latest = last.asStateFlow()

    fun ended() {
        cancel()
        endMs = now()
    }

    fun starting(id: Long) {
        if (endMs == null || startMs != null) return
        startMs = now()
        attempt = id
    }

    fun playing(id: Long) {
        if (id != attempt || playingMs != null) return
        val end = endMs ?: return
        val start = startMs ?: return
        val ready = now()
        playingMs = ready
        last.value = ContinuationTiming(start - end, ready - start)
    }

    fun advancing(id: Long) {
        if (id != attempt) return
        val ready = playingMs ?: return
        last.value = last.value?.copy(outputMs = now() - ready)
        cancel()
    }

    fun cancel() {
        endMs = null
        startMs = null
        playingMs = null
        attempt = null
    }
}

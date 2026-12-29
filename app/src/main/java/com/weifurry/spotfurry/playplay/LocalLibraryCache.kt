package com.weifurry.spotfurry.playplay

import com.weifurry.spotfurry.data.spotify.SpotifySessionException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal val PlayPlayToggleSnapshot.libraryRevision get() = revision.takeIf { enabled && authorized }

/** One in-memory value, shared only within the same local login. Never log the value. */
internal class LocalLibraryCache<T : Any>(private val current: () -> Long?) {
    private val mutex = Mutex()
    private var owner: Long? = null
    private var value: T? = null

    private suspend fun checkCurrent(generation: Long) {
        currentCoroutineContext().ensureActive()
        if (current() != generation) throw SpotifySessionException("CHANGED")
    }

    suspend fun get(generation: Long, read: suspend () -> T): T {
        checkCurrent(generation)
        return mutex.withLock {
            checkCurrent(generation)
            if (owner != generation) value = null
            val result = value ?: read()
            checkCurrent(generation)
            owner = generation
            value = result
            result
        }
    }

    suspend fun invalidate(generation: Long) = mutex.withLock {
        if (owner == generation) value = null
    }

    suspend fun discardStale() = mutex.withLock {
        if (owner != current()) value = null
    }
}

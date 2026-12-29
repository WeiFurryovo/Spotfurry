package com.weifurry.spotfurry.data.spotify

import com.weifurry.spotfurry.playplay.LocalLibraryCache
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalLibraryCacheTest {
    private var generation: Long? = 1L
    private val cache = LocalLibraryCache<String> { generation }

    private fun assertChanged(result: Result<String>) {
        assertEquals("CHANGED", (result.exceptionOrNull() as? SpotifySessionException)?.reason)
    }

    @Test fun concurrentReadersShareOneLoadWithinAGeneration() = runBlocking {
        val reply = CompletableDeferred<String>()
        val first = async(start = CoroutineStart.UNDISPATCHED) { cache.get(1) { reply.await() } }
        val second = async(start = CoroutineStart.UNDISPATCHED) { cache.get(1) { error("duplicate load") } }
        assertFalse(second.isCompleted)
        reply.complete("shared")
        assertEquals("shared", first.await())
        assertEquals("shared", second.await())
    }

    @Test fun switchingGenerationsReloadsAndRejectsOldRequests() = runBlocking {
        assertEquals("old", cache.get(1) { "old" })
        generation = 2L
        assertEquals("new", cache.get(2) { "new" })
        assertChanged(runCatching { cache.get(1) { error("stale load") } })
        assertEquals("new", cache.get(2) { error("lost new value") })
    }

    @Test fun switchRejectsBothLateReplyAndQueuedReaderBeforeItsLoad() = runBlocking {
        val reply = CompletableDeferred<String>()
        val loading = async(start = CoroutineStart.UNDISPATCHED) {
            runCatching { cache.get(1) { reply.await() } }
        }
        val waiting = async(start = CoroutineStart.UNDISPATCHED) {
            runCatching { cache.get(1) { error("stale waiter must not load") } }
        }
        assertFalse(waiting.isCompleted)
        generation = 2L
        val fresh = async(start = CoroutineStart.UNDISPATCHED) { cache.get(2) { "new" } }
        reply.complete("late")
        assertChanged(loading.await())
        assertChanged(waiting.await())
        assertEquals("new", fresh.await())
        assertEquals("new", cache.get(2) { error("lost new value") })
    }

    @Test fun cleanupOnlyEvictsInvalidatedOrStaleValues() = runBlocking {
        cache.get(1) { "first" }
        cache.invalidate(2)
        cache.discardStale()
        assertEquals("first", cache.get(1) { error("current value evicted") })
        cache.invalidate(1)
        assertEquals("second", cache.get(1) { "second" })
        generation = null
        cache.discardStale()
        assertChanged(runCatching { cache.get(1) { error("inactive load") } })
        generation = 1L
        assertEquals("third", cache.get(1) { "third" })
    }

    @Test fun cancelledLoaderCannotPublishEvenIfItReturnsAValue() = runBlocking {
        val loading = async(start = CoroutineStart.UNDISPATCHED) {
            cache.get(1) {
                cancel()
                "cancelled"
            }
        }
        loading.join()
        assertTrue(loading.isCancelled)
        assertEquals("retry", cache.get(1) { "retry" })
    }
}

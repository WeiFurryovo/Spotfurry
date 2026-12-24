package com.weifurry.spotfurry.data.spotify

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** One download at a time. Clearing never waits for I/O or allows an old download back in. */
internal class SpotifyCoverCache<T : Any>(
    private val sizeOf: (T) -> Int,
    private val fetch: suspend (String) -> T?
) {
    private val entries = LinkedHashMap<String, T>(8, 0.75f, true)
    private val download = Mutex()
    private val epoch = MutableStateFlow(0L)
    val generation: StateFlow<Long> = epoch

    @Synchronized
    fun clear() {
        entries.clear()
        epoch.value++
    }

    suspend fun load(url: String, generation: Long): T? = download.withLock {
        if (!isSpotifyCoverUrl(url)) return@withLock null
        synchronized(this) {
            if (generation != epoch.value) return@withLock null
            entries[url]?.let { return@withLock it }
        }
        val image = fetch(url) ?: return@withLock null
        currentCoroutineContext().ensureActive()
        synchronized(this) {
            if (generation != epoch.value) return@withLock null
            entries[url] = image
            while (entries.size > 6 || entries.values.sumOf(sizeOf) > 1_048_576) {
                entries.remove(entries.keys.first())
            }
            image
        }
    }
}

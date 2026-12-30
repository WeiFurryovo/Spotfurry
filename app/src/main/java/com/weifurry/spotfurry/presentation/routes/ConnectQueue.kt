package com.weifurry.spotfurry.presentation.routes

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import com.weifurry.spotfurry.data.spotify.SpotifyLibrarySong
import com.weifurry.spotfurry.playplay.PlayPlayLibraryClient
import com.weifurry.spotfurry.playplay.PlayPlayStateBus
import com.weifurry.spotfurry.playplay.libraryRevision
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

@Composable
internal fun rememberConnectQueue(
    library: PlayPlayLibraryClient,
    revision: Long,
    upcoming: List<SpotifyLibrarySong>,
    active: Boolean
): QueueData {
    if (!active) return QueueData()
    val account by PlayPlayStateBus.flow.collectAsStateWithLifecycle()
    if (account.libraryRevision != revision || library.generation != revision) return QueueData()
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val queue = remember(library, revision, upcoming) { ConnectQueueSnapshot(upcoming) }
    var metadata by remember(queue) { mutableStateOf(queue.known) }
    LaunchedEffect(lifecycle, queue) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            queue.fill(
                cached = metadata,
                current = { library.generation == revision && lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) },
                read = { ids -> library.queueMetadata(revision, ids).getOrThrow() },
                publish = { metadata = it }
            )
        }
    }
    return remember(queue, metadata) { queue.display(metadata) }
}

/** Lookup keys are unique, but every position (and its restrictions) belongs to the pushed queue. */
internal class ConnectQueueSnapshot(upcoming: List<SpotifyLibrarySong>) {
    private val slots = upcoming.take(20)
    val known = slots.filter { it.name.isNotBlank() }.associateBy { it.id }

    fun display(metadata: Map<String, SpotifyLibrarySong> = known): QueueData = QueueData(rows = slots.map { slot ->
        if (slot.name.isNotBlank()) return@map slot
        val track = metadata[slot.id]
        slot.copy(
            name = track?.name?.takeIf { it.isNotBlank() } ?: "未知歌曲",
            artists = slot.artists.ifBlank { track?.artists.orEmpty() },
            coverUrl = slot.coverUrl ?: track?.coverUrl,
            durationMs = slot.durationMs ?: track?.durationMs
        )
    })

    suspend fun fill(
        cached: Map<String, SpotifyLibrarySong> = known,
        current: () -> Boolean,
        read: suspend (List<String>) -> Map<String, SpotifyLibrarySong>,
        publish: (Map<String, SpotifyLibrarySong>) -> Unit
    ) {
        var metadata = cached
        val missing = slots.filter { it.name.isBlank() && it.id !in cached }.map { it.id }.distinct()
        for (batch in missing.chunked(PlayPlayLibraryClient.QUEUE_BATCH_SIZE)) {
            currentCoroutineContext().ensureActive()
            if (!current()) return
            val result = try {
                read(batch)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                emptyMap()
            }
            currentCoroutineContext().ensureActive()
            if (!current()) return
            val matches = result.filter { (id, song) -> id in batch && song.id == id && song.name.isNotBlank() }
            if (matches.isEmpty()) continue
            metadata = metadata + matches
            publish(metadata)
        }
    }
}

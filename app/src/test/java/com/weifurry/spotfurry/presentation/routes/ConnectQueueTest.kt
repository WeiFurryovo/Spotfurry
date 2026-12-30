package com.weifurry.spotfurry.presentation.routes

import com.weifurry.spotfurry.data.spotify.SpotifyLibrarySong
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.*
import org.junit.Test

class ConnectQueueTest {
    private fun song(index: Int, name: String = "") =
        SpotifyLibrarySong(index.toString().padStart(22, '0'), name, "", playable = true)

    private fun details(ids: List<String>) = ids.reversed().associateWith { id ->
        SpotifyLibrarySong(id, "曲目${id.toInt()}", "艺人", true, "封面", 1234)
    }

    @Test fun fillsOnlyBlankTitlesWhilePreservingRepeatedSlotsAndTheirRestrictions() = runBlocking {
        val known = song(1, "原曲名")
        val restricted = song(2, "  ").copy(artists = "原艺人", playable = false, coverUrl = "原封面", durationMs = 4321)
        val input = listOf(restricted, song(1), song(2), known)
        val queue = ConnectQueueSnapshot(input)
        var page = queue.display()
        assertEquals(listOf("未知歌曲", "原曲名", "未知歌曲", "原曲名"), page.rows!!.map { it.name })
        queue.fill(current = { true }, read = { ids ->
            assertEquals(listOf(restricted.id), ids)
            details(ids)
        }, publish = { page = queue.display(it) })
        val rows = requireNotNull(page.rows)
        assertEquals(input.map { it.id }, rows.map { it.id })
        assertEquals(restricted.copy(name = "曲目2"), rows[0])
        assertEquals(known, rows[1])
        assertEquals(song(2, "曲目2").copy(artists = "艺人", coverUrl = "封面", durationMs = 1234), rows[2])
        assertSame(known, rows[3])
        assertNull(page.message)
    }

    @Test fun boundsSlotsBeforeDeduplicationAndPublishesSerialBatchesInQueueOrder() = runBlocking {
        val input = ((1..10).toList() + 1 + (11..21)).map { song(it) }
        val queue = ConnectQueueSnapshot(input)
        val reads = mutableListOf<List<String>>()
        val pages = mutableListOf<List<SpotifyLibrarySong>>()
        queue.fill(current = { true }, read = { ids ->
            assertEquals(reads.size, pages.size)
            reads.add(ids)
            yield()
            details(ids)
        }, publish = { pages.add(requireNotNull(queue.display(it).rows)) })
        assertEquals((1..19).map { song(it).id }.chunked(10), reads)
        assertEquals(2, pages.size)
        assertEquals(11, pages.first().count { it.name != "未知歌曲" })
        assertEquals(input.take(20).map { "曲目${it.id.toInt()}" }, pages.last().map { it.name })
    }

    @Test fun failedBatchesNeverReplaceTheQueueOrEraseOtherBatches() = runBlocking {
        val input = (1..12).map { song(it) }
        val queue = ConnectQueueSnapshot(input)
        for (failed in listOf(setOf(0), setOf(1), setOf(0, 1))) {
            var page = queue.display()
            var reads = 0
            queue.fill(current = { true }, read = { ids ->
                if (reads++ in failed) throw IOException()
                details(ids)
            }, publish = { page = queue.display(it) })
            assertEquals(2, reads)
            assertNull(page.message)
            assertEquals(input.map { it.id }, page.rows!!.map { it.id })
            assertEquals(input.indices.map { if (it / 10 in failed) "未知歌曲" else "曲目${it + 1}" },
                page.rows!!.map { it.name })
        }
    }

    @Test fun rejectsUnrelatedAndEmptyResultsAndRetriesOnlyMissingIdsOnResume() = runBlocking {
        val input = (1..4).map { song(it) }
        val queue = ConnectQueueSnapshot(input)
        var cached = queue.known
        queue.fill(current = { true }, read = {
            details(listOf(song(1).id, song(9).id)) + mapOf(
                song(2).id to song(3, "错位"), song(4).id to song(4, " ")
            )
        }, publish = { cached = it })
        assertEquals(setOf(input.first().id), cached.keys)
        assertEquals(listOf("曲目1", "未知歌曲", "未知歌曲", "未知歌曲"), queue.display(cached).rows!!.map { it.name })
        queue.fill(cached, { true }, { ids ->
            assertEquals(input.drop(1).map { it.id }, ids)
            details(ids)
        }, { cached = it })
        assertEquals(input.map { it.id }.toSet(), cached.keys)
        queue.fill(cached, { true }, { throw AssertionError("unexpected retry") }, { fail() })
    }

    @Test fun staleBeforeOrDuringReadCannotPublishOrStartAnotherBatch() = runBlocking {
        val queue = ConnectQueueSnapshot((1..12).map { song(it) })
        for (initial in listOf(false, true)) {
            var current = initial
            var reads = 0
            queue.fill(current = { current }, read = { ids ->
                reads++
                current = false
                details(ids)
            }, publish = { fail("old queue") })
            assertEquals(if (initial) 1 else 0, reads)
        }
    }

    @Test fun cancellationIsNotTreatedAsMissingMetadataEvenIfTheReadReturns() = runBlocking {
        val queue = ConnectQueueSnapshot((1..11).map { song(it) })
        for (throws in listOf(false, true)) {
            var reads = 0
            val job = launch {
                queue.fill(current = { true }, read = { ids ->
                    reads++
                    if (throws) throw CancellationException()
                    currentCoroutineContext().cancel()
                    details(ids)
                }, publish = { fail("cancelled") })
            }
            job.join()
            assertTrue(job.isCancelled)
            assertEquals(1, reads)
        }
    }
}

package com.weifurry.spotfurry.playback

import com.weifurry.spotfurry.data.spotify.LibraryBinding
import com.weifurry.spotfurry.data.spotify.LibraryOrigin
import com.weifurry.spotfurry.data.spotify.SpotifyLibraryPage
import com.weifurry.spotfurry.data.spotify.SpotifyLibraryPlaylist
import com.weifurry.spotfurry.data.spotify.SpotifyLibraryQuery
import com.weifurry.spotfurry.data.spotify.SpotifyLibrarySong
import com.weifurry.spotfurry.data.spotify.TrackSearchPage
import com.weifurry.spotfurry.presentation.model.RepeatMode
import java.io.IOException
import kotlin.random.Random
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class WatchQueueOrderTest {
    private fun song(slot: Int, playable: Boolean = true) =
        SpotifyLibrarySong(slot.toString().padStart(22, '0'), "Song $slot", "Artist", playable)

    private class Library(private val rows: List<SpotifyLibrarySong?>) {
        private val source = SpotifyLibraryPlaylist("p".repeat(22), "Playlist", rows.size)
        val reads = mutableListOf<Int>()
        val load: QueuePageLoader = { feed, offset, valid ->
            assertTrue(valid())
            assertEquals(source.webUrl, feed.key)
            reads += offset
            page(offset)
        }

        fun page(offset: Int, binding: LibraryBinding? = null): WatchQueuePage {
            val query = SpotifyLibraryQuery(source, offset)
            val end = minOf(offset + query.pageSize, rows.size)
            val next = if (end < rows.size) query.next() else null
            val page = SpotifyLibraryPage(rows.subList(offset, end), rows.size, next, binding = binding)
            return WatchQueuePage.library(query, page)
        }
    }

    // The two occurrences of the same song straddle a whole page with no playable rows.
    private val library = Library(List(34) { slot ->
        when (slot) {
            2, 25, 31 -> song(slot)
            9, 21 -> song(9)
            0, 10, 17, 20, 33 -> song(slot, playable = false)
            else -> null
        }
    })

    private suspend fun WatchQueueOrder.move(
        pages: QueuePages,
        forward: Boolean = true,
        repeat: RepeatMode = RepeatMode.Off,
        natural: Boolean = false
    ) = step(forward, repeat, natural) { pages.get(it) { true } }

    @Test fun collectionButtonsUseTheEntireCollectionNotTheVisiblePage() = runBlocking {
        val visible = library.page(20)
        val first = checkNotNull(collectionSeed(visible, false, library.load, { true }))
        assertEquals(2, first.item.slot)
        assertFalse(first.shuffle)
        assertEquals(listOf(0), library.reads)

        val dense = Library(List(40) { song(it) })
        val random = Random(37)
        val starts = List(64) {
            val seed = checkNotNull(collectionSeed(dense.page(20), true, dense.load, { true }, random))
            assertTrue(seed.shuffle)
            seed.page.offset
        }
        assertEquals(setOf(0, 10, 20, 30), starts.toSet())
    }

    @Test fun collectionSkipsEmptyPagesAndTerminatesWithoutAnyPlayableSong() = runBlocking {
        val late = Library(List(23) { if (it == 22) song(it) else null })
        assertEquals(22, collectionSeed(late.page(0), false, late.load, { true })?.item?.slot)
        assertEquals(listOf(10, 20), late.reads)
        val empty = Library(List(23) { song(it, playable = false) })
        assertNull(collectionSeed(empty.page(10), true, empty.load, { true }, Random(2)))
    }

    @Test fun originalSlotsSurviveNullsAndDuplicatesInBothDirections() = runBlocking {
        val page = library.page(20)
        assertNull(page.select(0)) // unavailable
        assertNull(page.select(2)) // removed
        assertNull(page.select(10))
        assertTrue(page.matches(page.sourceKey, 21, 1))
        assertFalse(page.matches(page.sourceKey, 21, 0))
        assertFalse(page.matches("other", 21, 1))
        val current = WatchQueueOrder.start(checkNotNull(page.select(1)))
        val pages = QueuePages(page, library.load)
        val previous = checkNotNull(current.move(pages, forward = false))
        assertEquals(listOf(10, 0), library.reads)
        assertEquals(9, previous.item.slot)
        assertEquals(current.item.song, previous.item.song)
        assertEquals(21, previous.move(pages)?.item?.slot)
        assertEquals(25, current.move(pages)?.item?.slot)
    }

    private suspend fun roundTrip(start: WatchQueueOrder, pages: QueuePages, expected: List<Int>): List<Int> {
        var position = start
        val path = mutableListOf(start.item.slot)
        repeat(expected.size - 1) {
            position = checkNotNull(position.move(pages))
            path += position.item.slot
        }
        assertNull(position.move(pages))
        assertEquals(expected, path.sorted())
        assertEquals(start.item, position.move(pages, repeat = RepeatMode.Queue)?.item)
        for (slot in path.asReversed().drop(1)) {
            position = checkNotNull(position.move(pages, forward = false))
            assertEquals(slot, position.item.slot)
        }
        assertNull(position.move(pages, forward = false))
        return path
    }

    @Test fun shuffleVisitsEveryPlayableSlotOnceAndPreviousRetracesTheSameOrder() = runBlocking {
        val page = library.page(20)
        val seed = WatchQueueSeed(page, checkNotNull(page.item(21)), true)
        val paths = List(8) { n ->
            val start = WatchQueueOrder.start(seed, Random(n))
            assertEquals(21, start.item.slot)
            roundTrip(start, QueuePages(page, library.load), listOf(2, 9, 21, 25, 31))
        }
        assertTrue(paths.distinct().size > 1)
    }

    @Test fun trackRepeatOnlyAppliesToNaturalCompletion() = runBlocking {
        val page = library.page(20)
        val current = WatchQueueOrder.start(checkNotNull(page.select(1)))
        val pages = QueuePages(page, library.load)
        assertSame(current, current.move(pages, repeat = RepeatMode.Track, natural = true))
        assertTrue(library.reads.isEmpty())
        assertEquals(25, current.move(pages, repeat = RepeatMode.Track)?.item?.slot)
        assertEquals(9, current.move(pages, forward = false, repeat = RepeatMode.Track)?.item?.slot)
    }

    @Test fun queueRepeatWrapsAtTheFirstAndLastPlayableSlots() = runBlocking {
        val first = WatchQueueOrder.start(checkNotNull(library.page(0).select(2)))
        val pages = QueuePages(first.page, library.load)
        assertNull(first.move(pages, forward = false))
        val last = checkNotNull(first.move(pages, forward = false, repeat = RepeatMode.Queue))
        assertEquals(31, last.item.slot)
        assertNull(last.move(pages, natural = true))
        assertEquals(first.item, last.move(pages, repeat = RepeatMode.Queue, natural = true)?.item)
    }

    @Test fun queueRepeatWithOnePlayableSlotStopsAfterOneCircuit() = runBlocking {
        val sparse = Library(List(23) { if (it == 14) song(it) else null })
        val only = WatchQueueOrder.start(checkNotNull(sparse.page(10).select(4)))
        val pages = QueuePages(only.page, sparse.load)
        assertEquals(only.item, only.move(pages, repeat = RepeatMode.Queue)?.item)
        assertEquals(only.item, only.move(pages, forward = false, repeat = RepeatMode.Queue)?.item)
        assertEquals(listOf(20, 0), sparse.reads)
    }

    private fun search(offset: Int, binding: LibraryBinding? = null): WatchQueuePage {
        val songs = when (offset) {
            0 -> listOf(song(0), song(1, playable = false), song(2))
            10 -> emptyList()
            20, 30, 40, 50 -> List(3) { song(offset + it) }
            else -> error("Unexpected search offset $offset")
        }
        val next = if (offset == 50) null else offset + 10
        return WatchQueuePage.search("test", false, offset, TrackSearchPage(songs, next, binding = binding))
    }

    @Test fun libraryRejectsConflictingQueryAndPageBindings() {
        val binding = LibraryBinding(LibraryOrigin.LOCAL, 7L)
        val source = SpotifyLibraryPlaylist("p".repeat(22), "Playlist", 1)
        val query = SpotifyLibraryQuery(source, binding = binding)
        val page = SpotifyLibraryPage(listOf(song(0)), 1, null, binding = binding.copy())
        assertEquals(binding, WatchQueuePage.library(query, page).feed.binding)
        val other = page.copy(binding = binding.copy(generation = 8L))
        assertTrue(runCatching { WatchQueuePage.library(query, other) }.exceptionOrNull() is IllegalArgumentException)
    }

    @Test fun samePlaylistOrSearchCannotChangeBindingOnReload() = runBlocking {
        val web = LibraryBinding(LibraryOrigin.WEB, 7L)
        val local = web.copy(origin = LibraryOrigin.LOCAL)
        val conflicts = listOf(web to local, local to local.copy(generation = 8L), web to null, null to local)
        for (page in listOf(library::page, ::search)) {
            for ((initial, other) in conflicts) {
                val first = page(0, initial)
                val next = first.feed.size
                var response = page(next, other)
                assertEquals(first.sourceKey, response.sourceKey)
                val pages = QueuePages(first) { feed, offset, _ ->
                    assertEquals(initial, feed.binding)
                    assertEquals(next, offset)
                    response
                }
                assertTrue(runCatching { pages.get(next) { true } }.exceptionOrNull() is IllegalStateException)
                assertNull(pages.cached(next))
                response = page(next, initial?.copy())
                assertSame(response, pages.get(next) { true })
                assertSame(response, pages.cached(next))
            }
        }
    }

    @Test fun unknownTotalFollowsNextAcrossShortAndEmptyPagesEvenAfterEviction() = runBlocking {
        val expected = listOf(0, 2, 20, 21, 22, 30, 31, 32, 40, 41, 42, 50, 51, 52)
        val first = search(0)
        assertNull(first.total)
        for (shuffle in listOf(false, true)) {
            val seed = WatchQueueSeed(first, checkNotNull(first.item(0)), shuffle)
            val pages = QueuePages(first) { _, offset, _ -> search(offset) }
            val path = roundTrip(WatchQueueOrder.start(seed, Random(7)), pages, expected)
            if (!shuffle) assertEquals(expected, path)
        }
    }

    @Test fun unknownTotalCanWrapInBothDirections() = runBlocking {
        val pages = QueuePages(search(0)) { _, offset, _ -> search(offset) }
        val first = WatchQueueOrder.start(checkNotNull(search(0).select(0)))
        val last = checkNotNull(first.move(pages, forward = false, repeat = RepeatMode.Queue))
        assertEquals(52, last.item.slot)
        assertEquals(0, last.move(pages, repeat = RepeatMode.Queue)?.item?.slot)
    }

    @Test fun staleRequestsAndResponsesFromAnotherPageAreNeverCached() = runBlocking {
        val first = library.page(0)
        var valid = true
        val pages = QueuePages(first) { _, offset, _ ->
            valid = false
            library.page(offset)
        }
        assertTrue(runCatching { pages.get(10) { valid } }.exceptionOrNull() is IllegalStateException)
        assertNull(pages.cached(10))
        assertTrue(runCatching { pages.get(0) { false } }.exceptionOrNull() is IllegalStateException)
        for (wrongPage in listOf(first, search(10))) {
            val wrong = QueuePages(first) { _, _, _ -> wrongPage }
            assertTrue(runCatching { wrong.get(10) { true } }.exceptionOrNull() is IllegalStateException)
            assertNull(wrong.cached(10))
        }
    }

    @Test fun cancellationDuringLoadDiscardsEvenASuccessfulResponse() = runBlocking {
        val pages = QueuePages(library.page(0)) { _, offset, _ ->
            currentCoroutineContext().cancel()
            library.page(offset)
        }
        val request = launch { pages.get(10) { true } }
        request.join()
        assertTrue(request.isCancelled)
        assertNull(pages.cached(10))
    }

    @Test fun failedPageCanBeRetriedWithoutAdvancingOrSkippingTheSlot() = runBlocking {
        val current = WatchQueueOrder.start(checkNotNull(library.page(0).select(9)))
        val failure = IOException("offline")
        var attempts = 0
        val pages = QueuePages(current.page) { _, offset, _ ->
            if (attempts++ == 0) throw failure
            library.page(offset)
        }
        assertNull(current.step(true, RepeatMode.Off) { pages.cached(it) })
        assertSame(failure, runCatching { current.move(pages) }.exceptionOrNull())
        assertNull(pages.cached(10))
        assertEquals(9, current.item.slot)
        assertEquals(21, current.move(pages)?.item?.slot)
    }

    @Test fun cacheKeepsOnlyFourMostRecentlyUsedPagesIncludingTheInitialPage() = runBlocking {
        val dense = Library(List(60) { song(it) })
        val first = dense.page(0)
        val pages = QueuePages(first, dense.load)
        for (offset in listOf(10, 20, 30)) pages.get(offset) { true }
        assertSame(first, pages.get(0) { true })
        pages.get(40) { true }
        assertNull(pages.cached(10))
        assertSame(first, pages.cached(0))
        pages.get(10) { true }
        assertNull(pages.cached(20))
        assertEquals(listOf(10, 20, 30, 40, 10), dense.reads)
    }
}

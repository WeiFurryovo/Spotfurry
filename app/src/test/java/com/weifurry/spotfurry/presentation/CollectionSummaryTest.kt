package com.weifurry.spotfurry.presentation

import com.weifurry.spotfurry.data.spotify.SpotifyLibraryClient
import com.weifurry.spotfurry.data.spotify.SpotifyLibraryPage
import com.weifurry.spotfurry.data.spotify.SpotifyLibraryPlaylist
import com.weifurry.spotfurry.data.spotify.SpotifyLibraryQuery
import com.weifurry.spotfurry.data.spotify.SpotifyLibrarySong
import com.weifurry.spotfurry.presentation.routes.collectionSummary
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CollectionSummaryTest {
    private val id = "0123456789AaBbCcDdEeFf"
    private val query = SpotifyLibraryQuery(SpotifyLibraryPlaylist(id, "List", 2))
    private val track = SpotifyLibrarySong(id, "Track", "Artist", true, durationMs = 90_000)
    private val page = SpotifyLibraryPage(listOf(track, track), 2, null)

    @Test fun completePlaylistCountsDuplicates() {
        assertEquals("3 分钟", page.collectionSummary(query))
    }

    @Test fun neverReportOnePageAsTotalTime() {
        assertEquals("2 首", page.collectionSummary(query.copy(offset = 10)))
        assertEquals("2 首", page.copy(next = query.next()).collectionSummary(query))
        assertEquals("第 1 页", page.copy(total = null).collectionSummary(query))
        assertEquals("42 首", page.copy(total = 42).collectionSummary(query))
    }

    @Test fun missingDurationsAndUnavailableTracksUseCounts() {
        for (second in listOf(null, track.copy(durationMs = null), track.copy(durationMs = 0))) {
            assertEquals("2 首", page.copy(entries = listOf(track, second)).collectionSummary(query))
        }
    }

    @Test fun playlistCoverUsesTheSameImageAllowlistAsTracks() {
        val client = SpotifyLibraryClient()
        val url = "https://i.scdn.co/image/" + "a".repeat(40)
        fun read(image: String) = (client.decodePage(SpotifyLibraryQuery(),
            """{"items":[{"id":"$id","name":"List","images":[{"url":"$image"}]}]}"""
        ).entries.single() as SpotifyLibraryPlaylist).coverUrl
        assertEquals(url, read(url))
        assertNull(read("https://example.org/cover.jpg"))
    }
}

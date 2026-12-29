package com.weifurry.spotfurry.data.spotify

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class SpotifyAlbumSearchTest {
    private val id = "a".repeat(22)
    private val other = "b".repeat(22)
    private val cover = "https://i.scdn.co/image/" + "c".repeat(40)
    private val album = """{"type":"album","id":"$id","uri":"spotify:album:$id","name":"Record",
        "artists":[{"name":"A"},{"name":"B"}],"images":[{"width":300,"url":"$cover"}],
        "total_tracks":12,"tracks":{"total":2,"next":"ignored"}}"""

    @Test fun queryCannotChangeTheAlbumEndpointOrWindow() {
        assertEquals(
            "/search?q=%E9%9B%AA%20%2B%26type%3Dtrack%23&type=album&limit=10&offset=990",
            albumSearchPath("  雪 +&type=track#  ", 990)
        )
        val max = "🎵".repeat(40)
        assertTrue(albumSearchPath(max, 0).endsWith("&offset=0"))
        for (bad in listOf("   ", max + "x", "a\n", "\uD800")) {
            assertThrows(IllegalArgumentException::class.java) { albumSearchPath(bad, 0) }
        }
        for (bad in listOf(-10, 11, 1000, Int.MAX_VALUE)) {
            assertThrows(IllegalArgumentException::class.java) { albumSearchPath("abc", bad) }
        }
    }

    @Test fun directAlbumsKeepFirstMetadataWhileSavedAlbumsStillRequireWrappers() {
        val body = """{"tracks":{"items":[]},"albums":{"offset":0,"limit":10,"items":[
            {"album":${album.replace("Record", "Wrapped")}}, $album, ${album.replace("Record", "Duplicate")},
            {"id":"$other","uri":"spotify:album:$other","name":"Second","tracks":{"total":3},
                "images":[{"width":300,"url":"https://example.invalid/cover"}]}
        ]}}"""
        val first = SpotifyLibraryAlbum(id, "Record", "A / B", 12, cover)
        val second = SpotifyLibraryAlbum(other, "Second", "", 3)
        assertEquals(AlbumSearchPage(listOf(first, second), null), decodeAlbumSearch(body, 0))
        assertEquals(TrackSearchPage(emptyList(), null), decodeTrackSearch(body, 0))
        val saved = SpotifyLibraryClient().decodePage(SpotifyLibraryQuery(SpotifyLibrarySource.SavedAlbums),
            """{"items":[$album,{"album":$album}]}""")
        assertEquals(listOf(null, first), saved.entries)
    }

    @Test fun rowsNeedAnAlbumIdentityAndConsistentIdentifiers() {
        val page = decodeAlbumSearch("""{"albums":{"items":[
            null, {"album":$album}, {"type":"album","id":"../bad","name":"X"},
            {"id":"$id","name":"X"}, {"type":"album","id":"$id","name":"  "},
            {"type":"album","id":"$id","name":"X","is_local":true},
            {"type":"track","id":"$id","name":"X","uri":"spotify:album:$id"},
            {"type":"album","id":"$id","name":"X","uri":"spotify:track:$id"},
            {"type":"album","id":"$id","name":"X","uri":"spotify:album:$other"},
            {"type":"album","id":"$id","name":"X","uri":null}
        ]}}""", 0)
        assertTrue(page.albums.isEmpty())
    }

    @Test fun restrictedAlbumsKeepMetadataAndBlockTheirTracks() {
        val page = decodeAlbumSearch("""{"albums":{"items":[
            {"type":"album","id":"$id","name":"X","is_playable":false},
            {"type":"album","id":"$other","name":"Y","restrictions":{"reason":"market"}}
        ]}}""", 0)
        assertEquals(listOf("X", "Y"), page.albums.map { it.name })
        val client = SpotifyLibraryClient()
        for (entry in page.albums) {
            assertTrue(entry.restricted)
            assertEquals("https://open.spotify.com/album/${entry.id}", entry.webUrl)
            val tracks = client.decodePage(SpotifyLibraryQuery(entry),
                """{"items":[{"type":"track","id":"$id","name":"Song"}]}""")
            assertNull((tracks.entries.single() as SpotifyLibrarySong).remoteUri)
        }
    }

    @Test fun pagingAdvancesByTheRequestedWindowEvenAfterFiltering() {
        fun next(page: String, offset: Int = 20) = decodeAlbumSearch("""{"albums":$page}""", offset).nextOffset
        assertEquals(30, next("""{"items":[null],"next":"https://example.invalid/?offset=900"}"""))
        assertEquals(30, next("""{"items":[$album,$album],"total":31}"""))
        assertNull(next("""{"items":[],"next":null,"total":31}"""))
        assertNull(next("""{"items":[],"next":"ignored","total":30}"""))
        assertNull(next("""{"items":[],"next":"ignored","total":5000}""", 990))
    }

    @Test fun malformedPagesFailWithoutLeakingResponseData() {
        val oversized = List(11) { "null" }.joinToString()
        for (body in listOf(
            "private-body", """{"tracks":{"items":[]}}""", """{"albums":{"items":null}}""",
            """{"albums":{"items":[$oversized]}}""", """{"albums":{"items":[],"offset":10}}""",
            """{"albums":{"items":[],"limit":5}}""", """{"albums":{"items":[],"total":"12"}}""",
            """{"albums":{"items":[],"next":{"private-body":1}}}"""
        )) {
            val error = assertThrows(SpotifySessionException::class.java) { decodeAlbumSearch(body, 0) }
            assertEquals("DATA", error.reason)
            assertNull(error.cause)
            assertFalse(error.toString().contains("private-body"))
        }
    }
}

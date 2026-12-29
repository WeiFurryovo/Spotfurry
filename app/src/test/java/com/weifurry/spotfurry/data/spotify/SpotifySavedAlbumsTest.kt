package com.weifurry.spotfurry.data.spotify

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class SpotifySavedAlbumsTest {
    private val client = SpotifyLibraryClient()
    private val id = "0123456789AaBbCcDdEeFf"
    private val songId = id.reversed()
    private val cover = "https://i.scdn.co/image/" + "a".repeat(40)
    private val album = SpotifyLibraryAlbum(id, "Record", "A / B", 12, cover)
    private val saved = SpotifyLibraryQuery(SpotifyLibrarySource.SavedAlbums)
    private val tracks = SpotifyLibraryQuery(album)
    private val track = """{"id":"$songId","type":"track","name":"Song","uri":"spotify:track:$songId"}"""

    @Test fun albumQueriesUseDistinctWebPathsAndScopes() {
        assertTrue(saved.albumQuery)
        assertTrue(tracks.albumQuery)
        assertEquals("/me/albums?limit=5&offset=0", saved.pathAndQuery)
        assertEquals("user-library-read", saved.requiredScope)
        assertEquals("/albums/$id/tracks?limit=10&offset=0", tracks.pathAndQuery)
        assertEquals("", tracks.requiredScope)
    }

    @Test fun pagingUsesLocalWindowsInsteadOfResponseUrlsOrRowCounts() {
        for ((query, size) in listOf(saved to 5, tracks to 10)) {
            val page = client.decodePage(query, """{
                "items":[null],"total":12,"next":"https://example.invalid/other?offset=4000"
            }""")
            val next = requireNotNull(page.next)
            assertEquals(query.copy(offset = size), next)
            assertEquals(query.pathAndQuery.replace("offset=0", "offset=$size"), next.pathAndQuery)
            assertEquals(2, next.pageNumber)
            assertEquals(query, next.previous())
            assertNull(query.previous())
            assertNull(client.decodePage(next, """{"items":[],"next":null,"total":12}""").next)
        }
    }

    @Test fun offsetsMustBeAlignedAndLeaveRoomForThePage() {
        for ((query, size) in listOf(saved to 5, tracks to 10)) {
            val last = (Int.MAX_VALUE - size) / size * size
            assertNull(query.copy(offset = last).next())
            for (bad in listOf(-size, size / 2, last + size)) {
                assertThrows(IllegalArgumentException::class.java) { query.copy(offset = bad) }
            }
        }
    }

    @Test fun oversizedOrMismatchedResponsesAreRejected() {
        for (query in listOf(saved, tracks)) {
            val rows = List(query.pageSize + 1) { "null" }.joinToString()
            for (body in listOf("""{"items":[$rows]}""", """{"items":[],"offset":10}""", """{"items":[],"limit":50}""")) {
                assertThrows(IllegalArgumentException::class.java) { client.decodePage(query, body) }
            }
        }
    }

    @Test fun savedAlbumsReadNestedMetadataNotEmbeddedTrackPages() {
        val page = client.decodePage(saved, """{"items":[{"album":{
            "type":"album","id":"$id","uri":"spotify:album:$id","name":"Record",
            "artists":[{"name":"A"},{"name":"B"}],"images":[{"width":300,"url":"$cover"}],
            "total_tracks":12,"tracks":{"items":[$track]}
        }}],"total":1,"next":null}""")
        assertEquals(album, page.entries.single())
        assertNull(page.next)
    }

    @Test fun unsafeIdsWrongTypesAndMismatchedAlbumUrisAreRejected() {
        for (bad in listOf("../bad", "spotify:album:$id", id.dropLast(1) + "?")) {
            assertThrows(IllegalArgumentException::class.java) { album.copy(id = bad) }
        }
        val page = client.decodePage(saved, """{"items":[
            {"album":{"id":"../bad","type":"album","name":"X"}},
            {"album":{"id":"$id","type":"track","name":"X"}},
            {"album":{"id":"$id","type":"album","name":"X","uri":"spotify:album:$songId"}},
            {"id":"$id","type":"album","name":"X"},{"album":null}
        ]}""")
        assertEquals(List(5) { null }, page.entries)
    }

    @Test fun directTracksKeepSlotsAndInheritOnlyMissingArtistsAndAlbumArtwork() {
        val page = client.decodePage(tracks, """{"items":[
            $track,null,$track,{"id":"$songId","type":"track","name":"Song","artists":[{"name":"Guest"}]}
        ]}""")
        val song = SpotifyLibrarySong(songId, "Song", album.artists, true, cover)
        assertEquals(listOf(song, null, song, song.copy(artists = "Guest")), page.entries)
        assertEquals("spotify:track:$songId", (page.entries.first() as SpotifyLibrarySong).remoteUri)
    }

    @Test fun wrappedAndMismatchedTracksDoNotBecomePlayActions() {
        val page = client.decodePage(tracks, """{"items":[
            {"track":$track},{"id":"$songId","type":"track","name":"Song","uri":"spotify:track:$id"}
        ]}""")
        assertEquals(listOf(null, null), page.entries)
    }

    @Test fun trackAndAlbumRestrictionsBothPreventPlayback() {
        val limited = client.decodePage(tracks, """{"items":[
            {"id":"$songId","type":"track","name":"Song","is_playable":false},
            {"id":"$songId","type":"track","name":"Song","restrictions":{"reason":"market"}}
        ]}""")
        val restricted = SpotifyLibraryQuery(album.copy(restricted = true))
        val blocked = client.decodePage(restricted, """{"items":[$track]}""")
        assertEquals(2, limited.entries.size)
        for (entry in limited.entries + blocked.entries.single()) {
            val song = entry as SpotifyLibrarySong
            assertFalse(song.playable)
            assertNull(song.remoteUri)
        }
    }
}

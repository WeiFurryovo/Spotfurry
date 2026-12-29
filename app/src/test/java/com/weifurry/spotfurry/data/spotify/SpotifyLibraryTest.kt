package com.weifurry.spotfurry.data.spotify

import com.weifurry.spotfurry.data.spotify.SpotifyLibrarySource.LikedSongs
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class SpotifyLibraryTest {
    private val client = SpotifyLibraryClient()
    private val id = "0123456789AaBbCcDdEeFf"
    private val playlist = SpotifyLibraryPlaylist(id, "List", null)
    private val track = """{"id":"$id","name":"Song","type":"track","uri":"spotify:track:$id",
        "artists":[{"name":"A"},null,{}, {"name":"B"}],"unknown":true}"""

    @Test fun scopesAndRelativePathsMatchTheRequestedCollection() {
        val root = SpotifyLibraryQuery()
        val liked = SpotifyLibraryQuery(LikedSongs, 10)
        val detail = SpotifyLibraryQuery(playlist, 20)
        assertEquals("/me/playlists?limit=10&offset=0", root.pathAndQuery)
        assertEquals("/me/tracks?limit=10&offset=10", liked.pathAndQuery)
        assertEquals("/playlists/$id/items?limit=10&offset=20", detail.pathAndQuery)
        assertEquals("playlist-read-private", root.requiredScope)
        assertEquals("playlist-read-private", detail.requiredScope)
        assertEquals("user-library-read", liked.requiredScope)
    }

    @Test fun playlistCountsSupportBothFieldsAndNoCountDoesNotImplyEmpty() {
        val page = client.decodePage(SpotifyLibraryQuery(), """{
            "items":[
                {"id":"$id","name":"One","items":{"total":17},"tracks":{"total":1}},
                {"id":"$id","name":"Two","tracks":{"total":0}},
                {"id":"$id","name":"List","external_urls":{"spotify":"https://example.org"}},
                null,{"id":"../bad","name":"X"},{"id":"$id","name":"  "}
            ],"next":null,"total":6
        }""")
        assertEquals(6, page.entries.size)
        assertEquals(listOf(17, 0, null), page.entries.filterIsInstance<SpotifyLibraryPlaylist>().map { it.itemCount })
        assertEquals(playlist, page.entries[2])
        assertEquals("https://open.spotify.com/playlist/$id", playlist.webUrl)
        assertTrue(page.entries.drop(3).all { it == null })
    }

    @Test fun playlistVisibilityComesOnlyFromARealBoolean() {
        val page = client.decodePage(SpotifyLibraryQuery(), """{
            "items":[
                {"id":"$id","name":"a","public":true},
                {"id":"$id","name":"b","public":false},
                {"id":"$id","name":"c","public":null},
                {"id":"$id","name":"d","public":"false"},
                {"id":"$id","name":"e"}
            ]
        }""")
        val parsed = page.entries.filterIsInstance<SpotifyLibraryPlaylist>().map { it.isPublic }
        assertEquals(listOf(true, false, null, null, null), parsed)
    }

    @Test fun bothItemFormatsAndSavedTracksKeepDuplicatePositions() {
        val page = client.decodePage(SpotifyLibraryQuery(playlist), """{
            "items":[{"item":$track},null,{"track":$track},{"item":null},{"item":null,"track":$track}]
        }""")
        val song = page.entries.first() as SpotifyLibrarySong
        assertEquals(listOf(song, null, song, null, song), page.entries)
        assertEquals("Song", song.name)
        assertEquals("A / B", song.artists)
        assertEquals("spotify:track:$id", song.remoteUri)
        assertEquals("https://open.spotify.com/track/$id", song.webUrl)
        val saved = client.decodePage(SpotifyLibraryQuery(LikedSongs), """{"items":[{"track":$track}]}""")
        assertEquals(song, saved.entries.single())
    }

    @Test fun removedUnsupportedLocalAndMismatchedItemsNeverBecomePlayActions() {
        val page = client.decodePage(SpotifyLibraryQuery(playlist), """{
            "items":[
                {"item":null}, {"track":null}, {"is_local":true,"item":$track},
                {"item":{"type":"track","name":"X","id":"$id","is_local":true}},
                {"item":{"type":"episode","name":"X","id":"$id"},"track":$track},
                {"item":{"type":"track","name":"X","id":"$id","uri":"spotify:episode:$id"}},
                {"track":{"type":"track","name":"X","id":"$id","uri":"spotify:track:${id.reversed()}"}},
                {"track":{"type":"track","name":"X","id":"$id?x"}},
                {"track":{"id":"$id","name":"X"}}, {"track":false}
            ]
        }""")
        assertEquals(10, page.entries.size)
        assertTrue(page.entries.all { it == null })
    }

    @Test fun restrictedTracksKeepAttributionLinksButCannotPlay() {
        val page = client.decodePage(SpotifyLibraryQuery(LikedSongs), """{
            "items":[
                {"track":{"id":"$id","type":"track","name":"X","is_playable":false}},
                {"track":{"id":"$id","type":"track","name":"Y","restrictions":{"reason":"market"}}}
            ]
        }""")
        page.entries.forEach {
            val song = it as SpotifyLibrarySong
            assertFalse(song.playable)
            assertNull(song.remoteUri)
            assertEquals("https://open.spotify.com/track/$id", song.webUrl)
        }
    }

    @Test fun nextAndPreviousUseLocalOffsetsNotUrlsOrPlayableCounts() {
        val query = SpotifyLibraryQuery(LikedSongs)
        val page = client.decodePage(query, """{
            "items":[null,{"item":null}],"next":"https://example.org/me/player?offset=4000","total":11
        }""")
        val next = requireNotNull(page.next)
        assertEquals("/me/tracks?limit=10&offset=10", next.pathAndQuery)
        assertEquals(2, next.pageNumber)
        assertEquals(query, next.previous())
        assertNull(query.previous())
        assertNull(client.decodePage(next, """{"items":[],"offset":10,"next":null,"total":11}""").next)
    }

    @Test fun terminalAndEmptyPagesHaveNoAutomaticContinuation() {
        val query = SpotifyLibraryQuery()
        assertTrue(client.decodePage(query, """{"items":[],"total":0}""").entries.isEmpty())
        assertNull(client.decodePage(query, """{"items":[],"next":null,"total":45}""").next)
        assertNull(client.decodePage(query, """{"items":[null],"next":"ignored","total":1}""").next)
        assertNull(SpotifyLibraryQuery(offset = 100_000).next())
        assertNull(SpotifyLibraryQuery(LikedSongs, 2_147_483_630).next())
    }

    @Test fun badPagingDataDoesNotMasqueradeAsAnEmptyPlaylist() {
        listOf("{}", "[]", "not JSON", """{"items":null}""", """{"items":[],"offset":10}""").forEach {
            assertThrows(IllegalArgumentException::class.java) { client.decodePage(SpotifyLibraryQuery(), it) }
        }
        listOf(-10, 1, 100_010, Int.MAX_VALUE).forEach {
            assertThrows(IllegalArgumentException::class.java) { SpotifyLibraryQuery(offset = it) }
        }
    }

    @Test fun malformedResponsesAndMissingPlaylistsAreNotNetworkOrDeviceFailures() {
        val error = client.decodeResult(SpotifyLibraryQuery(), "private-body").exceptionOrNull()!!
        assertTrue(error.spotifyLibraryHint().contains("格式"))
        assertNull(error.cause)
        assertFalse(error.toString().contains("private-body"))
        assertFalse(SpotifyApiException(404).spotifyLibraryHint().contains("设备"))
        assertTrue(SpotifyApiException(403, Denial.SCOPE).spotifyLibraryHint().contains("重新授权"))
        assertTrue(SpotifyApiException(403).spotifyLibraryHint().contains("歌单"))
        assertTrue(SpotifyApiException(404).spotifyHint().contains("设备"))
    }

    @Test fun unsafeIdsCannotBeInterpolatedIntoRequestsLinksOrCommands() {
        listOf("", "abc", "../playlists", "spotify:track:$id", "${id}a", id.drop(1) + "?",
            id.drop(1) + "/", id.drop(1) + "中", "$id\n").forEach {
            assertThrows(IllegalArgumentException::class.java) { playlist.copy(id = it) }
            assertThrows(IllegalArgumentException::class.java) { SpotifyLibrarySong(it, "Song", "A", true) }
        }
    }

    @Test fun loggedOutAndMissingScopeFailLocallyBeforeCallingTheApi() = runBlocking {
        val store = object : SpotifySessionStore {
            override val state = SpotifySessionState()
            override fun load(): SpotifyTokens? = null
            override fun save(tokens: SpotifyTokens) = Unit
            override fun clear() = Unit
        }
        val session = SpotifySession(store)
        val queries = listOf(SpotifyLibraryQuery(LikedSongs), SpotifyLibraryQuery(SpotifyLibrarySource.SavedAlbums))
        val tracks = SpotifyLibraryQuery(SpotifyLibraryAlbum(id, "专辑", "歌手", 3))
        for (query in queries + tracks) {
            val signedOut = client.load(session, query).exceptionOrNull() as SpotifySessionException
            assertEquals("LOGIN", signedOut.reason)
        }
        session.acceptLegacy("test-only", 3600, "playlist-read-private").getOrThrow()
        for (query in queries) {
            val denied = client.load(session, query).exceptionOrNull() as SpotifySessionException
            assertEquals("SCOPE", denied.reason)
        }
    }
}

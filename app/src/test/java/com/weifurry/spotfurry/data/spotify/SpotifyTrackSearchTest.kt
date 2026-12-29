package com.weifurry.spotfurry.data.spotify

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class SpotifyTrackSearchTest {
    private val id = "a".repeat(22)
    private val other = "b".repeat(22)
    private val song = """{"id":"$id","type":"track","name":"雪","uri":"spotify:track:$id",
        "artists":[{"name":"A"},{"name":"B"}],"duration_ms":12345}"""

    @Test fun queryIsOneUtf8EncodedParameterOnTheFixedTrackEndpoint() {
        assertEquals("/search?q=abc&type=track&limit=10&offset=0", trackSearchPath("  abc  ", 0))
        assertEquals(
            "/search?q=%E9%9B%AA%20%F0%9F%8E%B5%2B%26%3D%25%23%3F%2F%2A~&type=track&limit=10&offset=990",
            trackSearchPath("雪 🎵+&=%#?/*~", 990)
        )
    }

    @Test fun boundsUseUtf16UnitsAndOnlyWholePages() {
        val max = "🎵".repeat(40)
        assertTrue(trackSearchPath(max, 10).endsWith("&offset=10"))
        listOf("", "   ", max + "x", "a\u0000b", "a\u0085b", "a\n", "\uD800").forEach {
            assertThrows(IllegalArgumentException::class.java) { trackSearchPath(it, 0) }
        }
        listOf(-10, 1, 999, 1000, Int.MAX_VALUE).forEach {
            assertThrows(IllegalArgumentException::class.java) { trackSearchPath("abc", it) }
        }
    }

    @Test fun onlyDirectCatalogTracksSurviveInFirstSeenOrder() {
        val page = decodeTrackSearch("""{
            "albums":{"items":[$song]},"tracks":{"offset":0,"limit":10,"items":[
                null, {"track":$song}, {"type":"track","id":"bad","name":"X"},
                {"type":"episode","id":"$other","name":"X"},
                {"type":"track","id":"$other","name":"X","is_local":true},
                {"type":"track","id":"$other","name":"X","uri":"spotify:track:$id"},
                {"type":"track","id":"$other"}, $song, ${song.replace("雪", "duplicate")},
                {"type":"track","id":"$other","name":"Y"}
            ]}}
        """, 0)
        assertEquals(listOf(id, other), page.songs.map { it.id })
        assertEquals(SpotifyLibrarySong(id, "雪", "A / B", true, durationMs = 12345), page.songs.first())
        assertEquals("Y", page.songs.last().name)
        assertNull(page.nextOffset)
    }

    @Test fun unplayableTracksRetainMetadataButNotPlayActions() {
        val page = decodeTrackSearch("""{"tracks":{"items":[
            {"type":"track","id":"$id","name":"X","is_playable":false},
            {"type":"track","id":"$other","name":"Y","restrictions":{"reason":"market"}}
        ]}}""", 0)
        assertEquals(2, page.songs.size)
        page.songs.forEach {
            assertFalse(it.playable)
            assertNull(it.remoteUri)
            assertEquals("https://open.spotify.com/track/${it.id}", it.webUrl)
        }
    }

    @Test fun continuationUsesTheRequestedWindowNotUrlsOrFilteredCounts() {
        fun next(page: String, offset: Int = 20) = decodeTrackSearch("""{"tracks":$page}""", offset).nextOffset
        assertEquals(30, next("""{"items":[null],"next":"https://example.invalid/?offset=900"}"""))
        assertEquals(30, next("""{"items":[$song,$song],"total":31}"""))
        assertNull(next("""{"items":[],"next":null,"total":31}"""))
        assertNull(next("""{"items":[],"next":"ignored","total":30}"""))
        assertNull(next("""{"items":[],"next":"ignored","total":5000}""", 990))
        assertEquals(TrackSearchPage(emptyList(), null), decodeTrackSearch("""{"tracks":{"items":[],"total":0}}""", 0))
    }

    @Test fun malformedAndOversizedPagesFailWithoutExposingTheResponse() {
        val oversized = List(11) { "null" }.joinToString()
        listOf(
            "private-body", "{}", """{"items":[]}""", """{"tracks":{"items":null}}""",
            """{"tracks":{"items":[$oversized]}}""", """{"tracks":{"items":[],"offset":10}}""",
            """{"tracks":{"items":[],"limit":50}}""", """{"tracks":{"items":[],"total":-1}}""",
            """{"tracks":{"items":[],"next":{"private-body":1}}}"""
        ).forEach { body ->
            val error = assertThrows(SpotifySessionException::class.java) { decodeTrackSearch(body, 0) }
            assertEquals("DATA", error.reason)
            assertNull(error.cause)
            assertFalse(error.toString().contains("private-body"))
        }
    }
}

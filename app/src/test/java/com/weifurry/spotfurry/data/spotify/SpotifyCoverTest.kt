package com.weifurry.spotfurry.data.spotify

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test

class SpotifyCoverTest {
    private val id = "0123456789AaBbCcDdEeFf"
    private fun url(n: Int) = "https://i.scdn.co/image/" + n.toString(16).padStart(40, '0')
    private val album = """{"images":[{"width":640,"url":"${url(1)}"},{"width":300,"url":"${url(2)}"},{"width":64,"url":"${url(3)}"}]}"""
    private val song = """{"id":"$id","name":"Example","type":"track","uri":"spotify:track:$id","album":$album}"""

    @Test fun playbackAndBothLibraryFormatsUseSameArtworkAndLink() {
        val playback = SpotifyPlaybackClient().decodePlayback("""{"item":$song}""")!!
        assertEquals(url(2), playback.coverUrl)
        assertEquals("https://open.spotify.com/track/$id", playback.webUrl)
        val result = SpotifyLibraryClient().decodePage(SpotifyLibraryQuery(SpotifyLibrarySource.LikedSongs),
            """{"items":[{"track":$song},{"item":$song}]}""")
        assertEquals(2, result.entries.size)
        result.entries.forEach {
            val entry = it as SpotifyLibrarySong
            assertEquals(playback.coverUrl, entry.coverUrl)
            assertEquals(playback.webUrl, entry.webUrl)
        }
    }

    @Test fun rejectExternalAddressesLocalFilesAndMismatchedTracks() {
        val good = url(9)
        assertTrue(isSpotifyCoverUrl(good))
        for (bad in listOf(good + "?abc", good + "#fragment", good.dropLast(1),
            good.replace("https:", "http:"), good.replace("i.scdn.co", "i.scdn.co.invalid"),
            good.replace("i.scdn.co", "i.scdn.co:443"), good.replace("image/", "other/"))) {
            assertFalse(isSpotifyCoverUrl(bad))
        }
        for (bad in listOf(song.replace("\"type\":\"track\"", "\"type\":\"episode\""),
            song.replace("spotify:track:", "spotify:episode:"), song.replace("\"name\"", "\"is_local\":true,\"name\""))) {
            val playback = SpotifyPlaybackClient().decodePlayback("""{"item":$bad}""")!!
            assertNull(playback.coverUrl)
            assertNull(playback.webUrl)
        }
    }

    @Test fun missingOrOversizedImagesDoNotBreakTheTrack() {
        assertNull(spotifyAlbumCover(null))
        assertNull(spotifyAlbumCover(Json.parseToJsonElement("""{"images":[null,{},1,{"url":"${url(1)}","width":64,"height":8192}]}""")))
        assertNull(SpotifyPlaybackClient().decodePlayback("""{"item":{"name":"Title","album":[]}}""")!!.coverUrl)
        assertEquals(url(9), spotifyAlbumCover(Json.parseToJsonElement("""{"images":[{"url":"${url(9)}","width":64}]}""")))
    }

    @Test fun leastRecentlyUsedAndByteLimitsAreIndependent() = runBlocking {
        var calls = 0
        val cache = SpotifyCoverCache<ByteArray>({ it.size }) { calls++; ByteArray(10) }
        assertNull(cache.load("invalid", 0L))
        repeat(6) { cache.load(url(it), 0L) }
        cache.load(url(0), 0L)
        cache.load(url(6), 0L)
        cache.load(url(0), 0L)
        assertEquals(7, calls)
        cache.load(url(1), 0L)
        assertEquals(8, calls)
        calls = 0
        val big = SpotifyCoverCache<String>({ 550_000 }) { calls++; it }
        for (i in listOf(1, 2, 1)) big.load(url(i), 0L)
        assertEquals(3, calls)
    }

    @Test fun signOutDiscardsAnInFlightImage() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var fetches = 0
        val cache = SpotifyCoverCache<String>({ it.length }) {
            fetches++
            started.complete(Unit)
            release.await()
            it
        }
        val first = async { cache.load(url(8), 0L) }
        started.await()
        cache.clear()
        release.complete(Unit)
        assertNull(first.await())
        assertNull(cache.load(url(8), 0L))
        assertEquals(url(8), cache.load(url(8), 1L))
        assertEquals(2, fetches)
    }
}

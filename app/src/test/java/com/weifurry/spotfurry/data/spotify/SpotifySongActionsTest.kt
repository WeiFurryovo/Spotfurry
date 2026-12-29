package com.weifurry.spotfurry.data.spotify

import org.junit.Assert.*
import org.junit.Test

class SpotifySongActionsTest {
    private val id = "000000000000000000000a"
    private val track = "https://open.spotify.com/track/$id"

    @Test fun trackUrisAndPlaylistPathsAreConstructedLocally() {
        assertEquals("spotify:track:$id", checkedTrackUri(track))
        assertEquals("spotify%3Atrack%3A$id", encodedTrack(track))
        assertEquals("/playlists/$id/items", playlistItemsPath(id))
        for (bad in listOf("$track?foo", "${track}x", track.replace(".com", ".org"), "spotify:track:$id")) {
            assertThrows(IllegalArgumentException::class.java) { checkedTrackUri(bad) }
        }
        assertThrows(IllegalArgumentException::class.java) { playlistItemsPath("$id/../foo") }
    }

    @Test fun queueIgnoresUnsupportedItemsButKeepsOrderAndRepeats() {
        val item = """{"id":"$id","name":"First","type":"track","artists":[{"name":"A"}]}"""
        val local = item.replace("\"type\"", "\"is_local\":true,\"type\"")
        val episode = item.replace("track", "episode")
        val raw = """{"currently_playing":$item,"queue":[$item,null,$local,$episode,$item]}"""
        val rows = decodeQueue(raw)
        assertEquals(listOf(id,id), rows.map { it.id })
        assertTrue(rows.all { it.artists == "A" })
        assertTrue(decodeQueue("""{"queue":[]}""").isEmpty())
        assertThrows(SpotifySessionException::class.java) { decodeQueue("{}") }
        assertThrows(SpotifySessionException::class.java) { decodeQueue("private broken data") }
    }

    @Test fun metadataLinksOnlyUseTypedIds() {
        assertEquals("https://open.spotify.com/album/$id", spotifyEntityPage("album", id))
        assertNull(spotifyEntityPage("artist", "https://example.org"))
        assertNull(spotifyEntityPage("../", id))
        assertNull(spotifyEntityPage("artist", null))
    }
}

package com.weifurry.spotfurry.presentation

import com.weifurry.spotfurry.data.spotify.SpotifyLibraryPlaylist
import com.weifurry.spotfurry.data.spotify.SpotifyLibrarySong
import com.weifurry.spotfurry.data.spotify.SpotifyLibrarySource.LikedSongs
import com.weifurry.spotfurry.data.spotify.SpotifyLibrarySource.Playlists
import com.weifurry.spotfurry.presentation.routes.LibraryBackTarget
import com.weifurry.spotfurry.presentation.routes.libraryBackTarget
import com.weifurry.spotfurry.presentation.routes.matchesPlayback
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SpotifyLibraryNavigationTest {
    private val id = "0123456789AaBbCcDdEeFf"
    private val playlist = SpotifyLibraryPlaylist(id, "List", 2)
    private val song = SpotifyLibrarySong(id, "Song", "Artist", true)

    @Test fun onlyTheReportedTrackIsHighlighted() {
        val other = song.copy(id = id.reversed())
        assertTrue(song.matchesPlayback(song.webUrl))
        assertFalse(other.matchesPlayback(song.webUrl))
        assertFalse(song.matchesPlayback(other.webUrl))
        assertFalse(song.matchesPlayback(playlist.webUrl))
        assertFalse(song.matchesPlayback(song.remoteUri))
        assertFalse(song.matchesPlayback(null))
        assertFalse(song.matchesPlayback(""))
        assertFalse(song.matchesPlayback("  "))
    }

    @Test fun directShelfReturnsToItsCallerAfterClosingSong() {
        for (source in listOf(playlist, LikedSongs)) {
            assertEquals(LibraryBackTarget.SONG_LIST, libraryBackTarget(source, source, true))
            assertEquals(LibraryBackTarget.PARENT, libraryBackTarget(source, source, false))
        }
    }

    @Test fun browsingFromPlaylistsKeepsTheIntermediateList() {
        for (source in listOf(playlist, LikedSongs)) {
            assertEquals(LibraryBackTarget.SONG_LIST, libraryBackTarget(Playlists, source, true))
            assertEquals(LibraryBackTarget.PLAYLISTS, libraryBackTarget(Playlists, source, false))
        }
        assertEquals(LibraryBackTarget.PARENT, libraryBackTarget(Playlists, Playlists, false))
    }
}

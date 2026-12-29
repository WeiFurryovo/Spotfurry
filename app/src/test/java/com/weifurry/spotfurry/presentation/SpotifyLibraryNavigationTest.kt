package com.weifurry.spotfurry.presentation

import com.weifurry.spotfurry.data.spotify.SpotifyLibraryAlbum
import com.weifurry.spotfurry.data.spotify.SpotifyLibrarySource.SavedAlbums
import com.weifurry.spotfurry.data.spotify.SpotifyLibraryPlaylist
import com.weifurry.spotfurry.data.spotify.SpotifyLibrarySong
import com.weifurry.spotfurry.data.spotify.SpotifyLibrarySource.LikedSongs
import com.weifurry.spotfurry.data.spotify.SpotifyLibrarySource.Playlists
import com.weifurry.spotfurry.playback.ActivePlayback
import com.weifurry.spotfurry.playback.WatchPhase
import com.weifurry.spotfurry.playback.WatchSource
import com.weifurry.spotfurry.playback.WatchStartResult
import com.weifurry.spotfurry.playback.WatchTrack
import com.weifurry.spotfurry.data.spotify.SpotifyApiException
import com.weifurry.spotfurry.playback.DeviceCheck
import com.weifurry.spotfurry.presentation.routes.ConnectLookup
import com.weifurry.spotfurry.presentation.routes.watchChoiceStatus
import kotlinx.coroutines.runBlocking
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

    @Test fun lateConnectFailureCannotOverwriteANewChoiceOrALocalStart() = runBlocking {
        val lookup = ConnectLookup()
        var selected = true
        lookup.load({ selected }) {
            selected = false
            Result.failure(SpotifyApiException(403))
        }
        assertEquals(DeviceCheck.Checking, lookup.check)
        lookup.load({ selected }) { error("no request after leaving Connect") }
        val other = ConnectLookup()
        other.load({ true }) { Result.success(DeviceCheck.Inactive) }
        assertEquals(DeviceCheck.Inactive, other.check)
    }

    @Test fun rejectedConnectCheckWaitsForAnotherExplicitTap() = runBlocking {
        val lookup = ConnectLookup()
        lookup.load({ true }) { Result.failure(SpotifyApiException(403)) }
        lookup.load({ true }) { error("automatic retry") }
        assertTrue((lookup.check as DeviceCheck.Failed).message.contains("设备列表（403）"))
    }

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

    @Test fun onlyConfirmedPlayOfThisSelectionReturnsToTheSameList() {
        val live = ActivePlayback(8L, WatchSource.PLAYPLAY, WatchTrack(WatchPhase.PLAYING, "", "", 0, 0, id))
        fun resolved(current: ActivePlayback?, result: WatchStartResult = WatchStartResult.Playing) =
            watchChoiceStatus(result, 8L, id, current)
        assertEquals(WatchStartResult.Playing, resolved(live))
        assertEquals(WatchStartResult.Playing, resolved(live, WatchStartResult.Paused))
        assertEquals(WatchStartResult.Paused, resolved(live.copy(track = live.track.copy(phase = WatchPhase.PAUSED))))
        assertEquals(null, resolved(live.copy(track = live.track.copy(phase = WatchPhase.WAITING))))
        assertEquals(WatchStartResult.Stopped, resolved(live.copy(id = 9L)))
        assertEquals(WatchStartResult.Stopped, resolved(live.copy(source = WatchSource.SAMPLE)))
        assertEquals(WatchStartResult.Stopped, resolved(live.copy(track = live.track.copy(catalogTrackId = id.reversed()))))
        assertEquals(WatchStartResult.Stopped, resolved(null))
        assertEquals(WatchStartResult.Rejected, resolved(live, WatchStartResult.Rejected))
        assertEquals(LibraryBackTarget.SONG_LIST, libraryBackTarget(Playlists, playlist, true))
    }

    @Test fun directShelfReturnsToItsCallerAfterClosingSong() {
        for (source in listOf(playlist, LikedSongs)) {
            assertEquals(LibraryBackTarget.SONG_LIST, libraryBackTarget(source, source, true))
            assertEquals(LibraryBackTarget.PARENT, libraryBackTarget(source, source, false))
        }
    }

    @Test fun directAlbumAndFullAlbumIndexHaveDifferentBackTargets() {
        val album = SpotifyLibraryAlbum(id, "唱片", "歌手", 12)
        for (source in listOf(SavedAlbums, album)) {
            assertEquals(LibraryBackTarget.SONG_LIST, libraryBackTarget(source, album, true))
        }
        assertEquals(LibraryBackTarget.PARENT, libraryBackTarget(album, album, false))
        assertEquals(LibraryBackTarget.ALBUMS, libraryBackTarget(SavedAlbums, album, false))
        assertEquals(LibraryBackTarget.PARENT, libraryBackTarget(SavedAlbums, SavedAlbums, false))
    }

    @Test fun browsingFromPlaylistsKeepsTheIntermediateList() {
        for (source in listOf(playlist, LikedSongs)) {
            assertEquals(LibraryBackTarget.SONG_LIST, libraryBackTarget(Playlists, source, true))
            assertEquals(LibraryBackTarget.PLAYLISTS, libraryBackTarget(Playlists, source, false))
        }
        assertEquals(LibraryBackTarget.PARENT, libraryBackTarget(Playlists, Playlists, false))
    }
}

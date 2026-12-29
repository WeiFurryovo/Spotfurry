package com.weifurry.spotfurry.presentation.components

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import com.weifurry.spotfurry.data.spotify.SpotifyLibraryPage
import com.weifurry.spotfurry.data.spotify.SpotifyLibraryPlaylist
import com.weifurry.spotfurry.data.spotify.SpotifyLibraryQuery
import com.weifurry.spotfurry.data.spotify.spotifyLibraryHint

// A pager may dispose its off-screen page. Keep just the current source in memory,
// never in saved state, and leave all network work to the visible composition.
internal class HomePlaylistStore : ViewModel() {
    private var current: HomePlaylistShelf? = null

    fun forSource(account: Long, desktopRevision: Long?, available: Boolean): HomePlaylistShelf {
        val previous = current
        if (previous != null && previous.account == account &&
            previous.desktopRevision == desktopRevision && previous.available == available
        ) return previous
        return HomePlaylistShelf(account, desktopRevision, available).also { current = it }
    }
}

internal class HomePlaylistShelf(val account: Long, val desktopRevision: Long?, val available: Boolean) {
    var playlists by mutableStateOf(emptyList<SpotifyLibraryPlaylist>())
        private set
    var next by mutableStateOf(if (available) SpotifyLibraryQuery() else null)
        private set
    var requested by mutableStateOf(next)
        private set
    var error by mutableStateOf<String?>(null)
        private set

    fun requestNext() {
        if (requested != null || next == null) return
        error = null
        requested = next
    }

    fun complete(query: SpotifyLibraryQuery, result: Result<SpotifyLibraryPage>) {
        if (requested != query) return
        requested = null
        result.onSuccess { page ->
            playlists = (playlists + page.entries.filterIsInstance<SpotifyLibraryPlaylist>()).distinctBy { it.id }
            next = page.next
        }.onFailure { error = it.spotifyLibraryHint() }
    }

    fun search(text: String): List<SpotifyLibraryPlaylist> {
        val query = text.trim()
        return if (query.isEmpty()) playlists else playlists.filter { it.name.contains(query, ignoreCase = true) }
    }
}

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
    // LaunchedEffect compares keys by value. Equal pages still need distinct attempts.
    class Request(val query: SpotifyLibraryQuery)
    var pending by mutableStateOf(next?.let(::Request))
        private set
    val requested get() = pending?.query
    var error by mutableStateOf<String?>(null)
        private set
    private var retry: SpotifyLibraryQuery? = null
    var emptyLabel by mutableStateOf("暂无可用歌单")
        private set

    fun requestNext() = request((retry ?: next)?.copy())

    fun refresh() = request(SpotifyLibraryQuery())

    private fun request(query: SpotifyLibraryQuery?) {
        if (!available || pending != null || query == null) return
        error = null
        retry = null
        pending = Request(query)
    }

    fun complete(query: SpotifyLibraryQuery, result: Result<SpotifyLibraryPage>) {
        if (requested !== query) return
        pending = null
        result.onSuccess { page ->
            val rows = page.entries.filterIsInstance<SpotifyLibraryPlaylist>()
            if (query.offset == 0) {
                val source = if (desktopRevision != null) "本机账号" else "Web 账号"
                emptyLabel = if (page.emptyFirstPage) "${source}暂无歌单" else "${source}的歌单暂不可用"
            }
            playlists = (if (query.offset == 0) rows else playlists + rows).distinctBy { it.id }
            next = page.next
        }.onFailure {
            // A failed refresh retries page one without discarding the previous rows or cursor.
            retry = query
            error = it.spotifyLibraryHint()
        }
    }

    fun search(text: String): List<SpotifyLibraryPlaylist> {
        val query = text.trim()
        return if (query.isEmpty()) playlists else playlists.filter { it.name.contains(query, ignoreCase = true) }
    }
}

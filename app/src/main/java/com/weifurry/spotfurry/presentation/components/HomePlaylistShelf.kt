package com.weifurry.spotfurry.presentation.components

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import com.weifurry.spotfurry.data.spotify.LibraryBinding
import com.weifurry.spotfurry.data.spotify.LibraryOrigin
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
    var emptyLabel by mutableStateOf("尚未确认歌单来源")
        private set
    var binding by mutableStateOf<LibraryBinding?>(null)
        private set
    var limited by mutableStateOf(false)
        private set

    fun requestNext() = request((retry ?: next)?.copy())

    fun refresh() = request(SpotifyLibraryQuery(binding = binding))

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
            val actual = page.binding
            if ((binding != null && actual != binding) || (query.binding != null && actual != query.binding) ||
                (actual?.origin == LibraryOrigin.WEB && actual.generation != account) ||
                (actual?.origin == LibraryOrigin.LOCAL && actual.generation != desktopRevision) ||
                (page.next?.binding != null && page.next.binding != actual)) {
                retry = query
                error = "歌单来源已变化，请重新打开"
                return
            }
            binding = actual
            limited = page.limited
            val rows = page.entries.filterIsInstance<SpotifyLibraryPlaylist>()
            if (query.offset == 0) {
                val source = when (actual?.origin) {
                    LibraryOrigin.WEB -> "Web 账号"
                    LibraryOrigin.LOCAL -> "本机账号"
                    null -> null
                }
                emptyLabel = when {
                    limited -> "歌单扫描已达上限"
                    source == null -> "尚未确认歌单来源"
                    // Liked Songs has its own entry even when the ordinary playlist index is empty.
                    page.emptyFirstPage -> "${source}暂无其他歌单"
                    else -> "${source}的歌单暂不可用"
                }
            }
            playlists = (if (query.offset == 0) rows else playlists + rows).distinctBy { it.id }
            next = page.next?.copy(binding = actual)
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

package com.weifurry.spotfurry.presentation.components

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import com.weifurry.spotfurry.data.spotify.Denial
import com.weifurry.spotfurry.data.spotify.SpotifyApiException
import com.weifurry.spotfurry.data.spotify.SpotifySessionException
import com.weifurry.spotfurry.data.spotify.SpotifyLibraryAlbum
import com.weifurry.spotfurry.data.spotify.SpotifyLibraryPage
import com.weifurry.spotfurry.data.spotify.SpotifyLibraryQuery
import com.weifurry.spotfurry.data.spotify.SpotifyLibrarySource.SavedAlbums
import com.weifurry.spotfurry.data.spotify.spotifyAlbumHint

// Only the first album page is shared by Home, Library and the full album index.
// No collection metadata is persisted in navigation or on disk.
internal class SavedAlbumStore : ViewModel() {
    private var current: SavedAlbumPreview? = null

    fun forAccount(account: Long, access: AlbumAccess, localRevision: Long? = null): SavedAlbumPreview {
        val existing = current
        if (existing != null && existing.account == account && existing.access == access && existing.localRevision == localRevision) return existing
        return SavedAlbumPreview(account, access, localRevision).also { current = it }
    }
}

internal enum class AlbumAccess { LOGIN, PERMISSION, READ }

internal fun albumAccess(signedIn: Boolean, scopes: Set<String>?, localAuthorized: Boolean = false): AlbumAccess = when {
    localAuthorized -> AlbumAccess.READ
    !signedIn -> AlbumAccess.LOGIN
    scopes != null && "user-library-read" !in scopes -> AlbumAccess.PERMISSION
    else -> AlbumAccess.READ // Older sessions with unknown grants can still try the read.
}

internal class SavedAlbumPreview(val account: Long, val access: AlbumAccess, val localRevision: Long? = null) {
    var pending by mutableStateOf(if (access == AlbumAccess.READ) SpotifyLibraryQuery(SavedAlbums) else null)
        private set
    var page by mutableStateOf<SpotifyLibraryPage?>(null)
        private set
    var error by mutableStateOf(when (access) {
        AlbumAccess.LOGIN -> "登录 Spotify 查看专辑"
        AlbumAccess.PERMISSION -> "请授权读取音乐库"
        AlbumAccess.READ -> null
    })
        private set
    // An endpoint denial is not an empty collection. Catalog search is a separate,
    // explicit action, and is unlikely to help if the app itself was denied access.
    var offerCatalogSearch by mutableStateOf(access == AlbumAccess.PERMISSION)
        private set
    private var loadedAt: Long? = null

    val preview get() = page?.entries.orEmpty().filterIsInstance<SpotifyLibraryAlbum>().distinctBy { it.id }.take(3)

    fun refreshIfStale(now: Long) {
        // Recheck on return, never poll while the user browses or listens.
        val last = loadedAt ?: return
        if (now - last >= 60_000L) refresh()
    }

    fun refresh() {
        if (access != AlbumAccess.READ || pending != null) return
        error = null
        offerCatalogSearch = false
        loadedAt = null
        pending = SpotifyLibraryQuery(SavedAlbums)
    }

    fun complete(request: SpotifyLibraryQuery, result: Result<SpotifyLibraryPage>, now: Long) {
        if (pending !== request) return
        pending = null
        result.onSuccess {
            page = it
            loadedAt = now
        }.onFailure { cause ->
            val transient = (cause is SpotifySessionException && cause.reason == "NETWORK") ||
                (cause is SpotifyApiException && cause.statusCode in 500..599)
            // A brief disconnect should not erase the preview. Only transient failures
            // can retry on a later visit; denial or lost access drops the cached rows.
            if (transient) loadedAt = now else page = null
            offerCatalogSearch = (cause is SpotifySessionException && cause.reason == "SCOPE") ||
                (cause is SpotifyApiException && cause.statusCode == 403 &&
                    (cause.denial == Denial.SCOPE || cause.denial == Denial.UNKNOWN))
            error = cause.spotifyAlbumHint()
        }
    }
}

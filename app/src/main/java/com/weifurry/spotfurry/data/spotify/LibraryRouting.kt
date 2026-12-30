package com.weifurry.spotfurry.data.spotify

import com.weifurry.spotfurry.playplay.PlaylistScanException
import com.weifurry.spotfurry.playplay.PlaylistScanReason
import com.weifurry.spotfurry.playplay.PlaylistScanStats
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

// Process-local counters only. A generation is meaningful only within its own origin.
internal enum class LibraryOrigin { WEB, LOCAL }
internal data class LibraryBinding(val origin: LibraryOrigin, val generation: Long)

internal enum class LibraryRead(val supportsLocal: Boolean) {
    PLAYLISTS(true), LIKES(true), PLAYLIST_TRACKS(true), SAVED_ALBUMS(true), ALBUM_TRACKS(true),
    TRACK_SEARCH(true), ALBUM_SEARCH(true)
}

internal val SpotifyLibrarySource.read: LibraryRead get() = when (this) {
    SpotifyLibrarySource.Playlists -> LibraryRead.PLAYLISTS
    SpotifyLibrarySource.LikedSongs -> LibraryRead.LIKES
    is SpotifyLibraryPlaylist -> LibraryRead.PLAYLIST_TRACKS
    SpotifyLibrarySource.SavedAlbums -> LibraryRead.SAVED_ALBUMS
    is SpotifyLibraryAlbum -> LibraryRead.ALBUM_TRACKS
}

internal data class LibraryAccounts(val web: Long, val local: Long?) {
    fun binding(read: LibraryRead): LibraryBinding = if (read.supportsLocal && local != null) {
        LibraryBinding(LibraryOrigin.LOCAL, local)
    } else LibraryBinding(LibraryOrigin.WEB, web)

    fun accepts(query: SpotifyLibraryQuery) = query.binding == null || binding(query.source.read) == query.binding
}

internal interface LocalLibrarySource {
    val generation: Long?
    suspend fun load(query: SpotifyLibraryQuery): Result<SpotifyLibraryPage>
    suspend fun searchTracks(text: String, offset: Int, binding: LibraryBinding): Result<TrackSearchPage> =
        Result.failure(SpotifySessionException("LOCAL_UNAVAILABLE"))
    suspend fun searchAlbums(text: String, offset: Int, binding: LibraryBinding): Result<AlbumSearchPage> =
        Result.failure(SpotifySessionException("LOCAL_UNAVAILABLE"))
}

internal interface WebLibraryApi {
    suspend fun libraryGet(accessToken: String, query: SpotifyLibraryQuery): Result<String>
    suspend fun searchTracks(accessToken: String, text: String, offset: Int): Result<TrackSearchPage>
    suspend fun searchAlbums(accessToken: String, text: String, offset: Int): Result<AlbumSearchPage>
}

internal enum class LibraryStatus { OK, LIMITED, HTTP, LOGIN, SCOPE, DATA, NETWORK, UNAVAILABLE, STALE, FAILED }

// The allowlist is structural: no text, URLs, user IDs, exception objects or page contents.
internal data class LibraryReport(
    val origin: LibraryOrigin,
    val status: LibraryStatus,
    val http: Int? = null,
    val scan: PlaylistScanStats? = null
) {
    companion object {
        fun from(origin: LibraryOrigin, result: Result<*>): LibraryReport {
            val error = result.exceptionOrNull()
            val scan = (result.getOrNull() as? SpotifyLibraryPage)?.scan ?: (error as? PlaylistScanException)?.stats
            val http = (error as? SpotifyApiException)?.statusCode?.takeIf { it in 100..599 }
            val status = when {
                http != null -> LibraryStatus.HTTP
                scan?.reason == PlaylistScanReason.PAGE_LIMIT -> LibraryStatus.LIMITED
                error == null -> LibraryStatus.OK
                error is PlaylistScanException -> LibraryStatus.DATA
                error is SpotifySessionException -> when (error.reason) {
                    "LOGIN", "EXPIRED" -> LibraryStatus.LOGIN
                    "SCOPE" -> LibraryStatus.SCOPE
                    "DATA" -> LibraryStatus.DATA
                    "NETWORK" -> LibraryStatus.NETWORK
                    "LOCAL_UNAVAILABLE" -> LibraryStatus.UNAVAILABLE
                    "HASH_STALE" -> LibraryStatus.STALE
                    else -> LibraryStatus.FAILED
                }
                else -> LibraryStatus.FAILED
            }
            return LibraryReport(origin, status, http, scan)
        }
    }
}

// One last completed read per category. A newer start fences an older completion,
// including after a failed refresh. Opening the report never invokes a transport.
internal class LibraryDiagnostics {
    class Ticket(val accounts: LibraryAccounts, val read: LibraryRead, val origin: LibraryOrigin)
    private var owner: LibraryAccounts? = null
    private val latest = mutableMapOf<LibraryRead, Ticket>()
    private val reports = MutableStateFlow<Map<LibraryRead, LibraryReport>>(emptyMap())
    val flow = reports.asStateFlow()

    @Synchronized fun resetIfChanged(accounts: LibraryAccounts) {
        if (owner == accounts) return
        owner = accounts
        latest.clear()
        reports.value = emptyMap()
    }

    @Synchronized fun begin(accounts: LibraryAccounts, read: LibraryRead): Ticket {
        resetIfChanged(accounts)
        return Ticket(accounts, read, accounts.binding(read).origin).also { latest[read] = it }
    }

    @Synchronized fun finish(ticket: Ticket, accounts: LibraryAccounts, result: Result<*>) {
        if (ticket.accounts != accounts || owner != accounts || latest[ticket.read] !== ticket) return
        latest.remove(ticket.read)
        reports.value = reports.value + (ticket.read to LibraryReport.from(ticket.origin, result))
    }

    @Synchronized fun belongsTo(accounts: LibraryAccounts) = owner == accounts
}

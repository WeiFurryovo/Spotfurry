package com.weifurry.spotfurry.presentation.routes

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.weifurry.spotfurry.data.spotify.Denial
import com.weifurry.spotfurry.data.spotify.SpotifyApiException
import com.weifurry.spotfurry.data.spotify.SpotifyLibraryClient
import com.weifurry.spotfurry.data.spotify.SpotifyLibraryQuery
import com.weifurry.spotfurry.data.spotify.SpotifyLibrarySource.Playlists
import com.weifurry.spotfurry.data.spotify.SpotifyLibrarySource.SavedAlbums
import com.weifurry.spotfurry.data.spotify.SpotifyPlaybackClient
import com.weifurry.spotfurry.data.spotify.SpotifySession
import com.weifurry.spotfurry.data.spotify.SpotifySessionException
import com.weifurry.spotfurry.data.spotify.spotifyAlbumHint
import com.weifurry.spotfurry.data.spotify.spotifyLibraryHint
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

// Per account screen, never shared with the Home shelf or saved across navigation.
internal class WebLibraryCheck(private val session: SpotifySession, private val generation: Long) {
    class Request
    data class Status(val text: String, val failed: Boolean = false)
    data class Report(val albums: Status, val playlists: Status?, val sharedDenial: Boolean = false)

    var pending by mutableStateOf<Request?>(null)
        private set
    var report by mutableStateOf<Report?>(null)
        private set

    private val api = SpotifyPlaybackClient()
    private val decoder = SpotifyLibraryClient(api = api) // Web only, even for playlists.

    fun start() {
        if (pending != null || generation != session.accountGeneration()) return
        report = null
        pending = Request()
    }

    fun cancel() {
        pending = null
        report = null
    }

    suspend fun execute(
        request: Request,
        active: () -> Boolean,
        get: suspend (String, SpotifyLibraryQuery) -> Result<String> = api::libraryGet
    ) {
        // authorized() owns expiry, including invalidating an expired short session.
        fun current() = pending === request && active() && generation == session.accountGeneration()

        suspend fun read(query: SpotifyLibraryQuery): Result<Status> = session.authorized(query.requiredScope) { token ->
            // Authorization can suspend for a refresh. Check again before sending either GET.
            if (!current()) return@authorized Result.failure(SpotifySessionException("CHANGED"))
            val body = get(token, query).getOrElse { return@authorized Result.failure(it) }
            withContext(Dispatchers.Default) {
                decoder.decodeResult(query, body).map { page ->
                    Status(when {
                        page.emptyFirstPage -> "可读（空）"
                        page.entries.none { it != null } -> "可读 · 本页无可用项"
                        else -> "可读"
                    })
                }
            }
        }

        try {
            if (!current()) return
            val first = read(SpotifyLibraryQuery(SavedAlbums))
            currentCoroutineContext().ensureActive()
            if (!current()) return
            val albums = first.getOrElse { Status(it.spotifyAlbumHint(), failed = true) }
            val second = if (first.exceptionOrNull().canCheckPlaylists()) read(SpotifyLibraryQuery(Playlists)) else null
            currentCoroutineContext().ensureActive()
            if (!current()) return
            // Compare typed failures from this single check, not localized strings or cached results.
            // Two refusals do not prove an allowlist issue or a particular account state.
            val shared = first.exceptionOrNull().unknownForbidden() && second?.exceptionOrNull().unknownForbidden()
            val playlists = second?.getOrElse { Status(it.spotifyLibraryHint(), failed = true) }
            report = Report(albums, playlists, sharedDenial = shared)
        } finally {
            if (pending === request) pending = null
        }
    }
}

private fun Throwable?.unknownForbidden() =
    this is SpotifyApiException && statusCode == 403 && denial == Denial.UNKNOWN

// Only endpoint-specific failures warrant a second request. Stop on session,
// transport, rate limit, app allowlist and other service-wide failures.
private fun Throwable?.canCheckPlaylists(): Boolean = when (this) {
    null -> true
    is SpotifySessionException -> reason == "SCOPE" || reason == "DATA"
    is SpotifyApiException -> denial != Denial.ALLOWLIST && (statusCode == 400 || statusCode == 403 || statusCode == 404)
    else -> false
}

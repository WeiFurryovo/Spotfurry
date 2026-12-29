package com.weifurry.spotfurry.data.spotify

import com.weifurry.spotfurry.playplay.PlayPlayConstants
import com.weifurry.spotfurry.playplay.PlayPlayDesktopClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject

private const val PAGE_SIZE = 10
private const val MAX_PLAYLIST_OFFSET = 100_000
private const val OPEN_SPOTIFY = "https://open.spotify.com"
private val catalogId = Regex("[a-zA-Z0-9]{22}")

internal sealed interface SpotifyLibrarySource {
    val webUrl: String

    data object Playlists : SpotifyLibrarySource {
        override val webUrl = "$OPEN_SPOTIFY/collection/playlists"
    }

    data object LikedSongs : SpotifyLibrarySource {
        override val webUrl = "$OPEN_SPOTIFY/collection/tracks"
    }
}

internal sealed interface SpotifyLibraryEntry

internal data class SpotifyLibraryPlaylist(
    val id: String,
    val name: String,
    val itemCount: Int?
) : SpotifyLibrarySource, SpotifyLibraryEntry {
    init { require(catalogId.matches(id)) }

    override val webUrl = "$OPEN_SPOTIFY/playlist/$id"
}

internal data class SpotifyLibrarySong(
    val id: String,
    val name: String,
    val artists: String,
    val playable: Boolean,
    val coverUrl: String? = null
) : SpotifyLibraryEntry {
    init { require(catalogId.matches(id)) }

    val webUrl = "$OPEN_SPOTIFY/track/$id"
    val remoteUri: String? = if (playable) "spotify:track:$id" else null
}

internal data class SpotifyLibraryQuery(
    val source: SpotifyLibrarySource = SpotifyLibrarySource.Playlists,
    val offset: Int = 0
) {
    private val maxOffset = if (source == SpotifyLibrarySource.Playlists) MAX_PLAYLIST_OFFSET
        else Int.MAX_VALUE - PAGE_SIZE

    init { require(offset in 0..maxOffset && offset % PAGE_SIZE == 0) }

    val requiredScope = if (source == SpotifyLibrarySource.LikedSongs) "user-library-read"
        else "playlist-read-private"
    val pathAndQuery = when (source) {
        SpotifyLibrarySource.Playlists -> "/me/playlists"
        SpotifyLibrarySource.LikedSongs -> "/me/tracks"
        is SpotifyLibraryPlaylist -> "/playlists/${source.id}/items"
    } + "?limit=$PAGE_SIZE&offset=$offset"

    val pageNumber: Int get() = offset / PAGE_SIZE + 1
    fun previous() = if (offset == 0) null else copy(offset = offset - PAGE_SIZE)
    fun next() = if (offset + PAGE_SIZE > maxOffset) null else copy(offset = offset + PAGE_SIZE)
}

internal data class SpotifyLibraryPage(
    // Keep the original slots, including removed items and repeated songs.
    val entries: List<SpotifyLibraryEntry?>,
    val total: Int?,
    val next: SpotifyLibraryQuery?
)

internal class SpotifyLibraryClient(
    private val playPlayClient: PlayPlayDesktopClient? = null,
    private val api: SpotifyPlaybackClient = SpotifyPlaybackClient()
) {
    suspend fun load(session: SpotifySession, query: SpotifyLibraryQuery): Result<SpotifyLibraryPage> {
        val desktop = playPlayClient?.takeIf { it.canUseForLibrary() }
        if (desktop != null) {
            return loadWithDesktop(desktop, query)
        }
        return session.authorized(query.requiredScope) { accessToken ->
            val body = api.libraryGet(accessToken, query.pathAndQuery)
                .getOrElse { return@authorized Result.failure(it) }
            withContext(Dispatchers.Default) { decodeResult(query, body) }
        }
    }

    private suspend fun loadWithDesktop(
        desktop: PlayPlayDesktopClient,
        query: SpotifyLibraryQuery
    ): Result<SpotifyLibraryPage> {
        val headers = mapOf("User-Agent" to PlayPlayConstants.DESKTOP_USER_AGENT)
        for (attempt in 0..1) {
            val accessToken = try {
                desktop.ensureAccessToken(forceRefresh = attempt > 0)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                desktop.clearCredentialsIfInvalid(e.message)
                return Result.failure(
                    if (attempt > 0 || e.message?.contains("invalid_grant", ignoreCase = true) == true) {
                        SpotifySessionException("EXPIRED")
                    } else {
                        SpotifySessionException("NETWORK")
                    }
                )
            }
            val result = api.libraryGet(accessToken, query.pathAndQuery, extraHeaders = headers)
            if (result.isSuccess) {
                return withContext(Dispatchers.Default) { decodeResult(query, result.getOrThrow()) }
            }
            val failure = result.exceptionOrNull()
            val apiError = failure.findApiException()
            if (apiError?.statusCode == 401 && attempt == 0) {
                continue
            }
            if (apiError?.statusCode == 401) {
                return Result.failure(SpotifySessionException("EXPIRED"))
            }
            return Result.failure(apiError ?: failure ?: SpotifySessionException("NETWORK"))
        }
        return Result.failure(SpotifySessionException("EXPIRED"))
    }

    private fun Throwable?.findApiException(): SpotifyApiException? {
        var current = this
        var depth = 0
        while (current != null && depth < 16) {
            if (current is SpotifyApiException) return current
            current = current.cause
            depth++
        }
        return null
    }

    internal fun decodeResult(query: SpotifyLibraryQuery, body: String): Result<SpotifyLibraryPage> =
        try {
            Result.success(decodePage(query, body))
        } catch (_: IllegalArgumentException) {
            // A serialization exception may include the user's response body.
            Result.failure(SpotifySessionException("DATA"))
        }

    internal fun decodePage(query: SpotifyLibraryQuery, body: String): SpotifyLibraryPage {
        val page = Json.parseToJsonElement(body).jsonObject
        val items = requireNotNull(page["items"] as? JsonArray)
        require(items.size <= PAGE_SIZE)
        require("offset" !in page || page.count("offset") == query.offset)
        val entries = items.map { element ->
            val row = element as? JsonObject ?: return@map null
            if (query.source == SpotifyLibrarySource.Playlists) row.playlist() else row.song()
        }
        val total = page.count("total")
        // Never request a response-supplied URL. Page by the requested window, not
        // the number of songs still playable after filtering, and only on demand.
        val next = query.next()?.takeIf { candidate ->
            (total == null || candidate.offset < total) &&
                if ("next" in page) !page.string("next").isNullOrBlank() else total != null
        }
        return SpotifyLibraryPage(entries, total, next)
    }
}

private fun JsonObject.playlist(): SpotifyLibraryPlaylist? {
    val id = string("id")?.takeIf(catalogId::matches) ?: return null
    val name = string("name")?.takeIf(String::isNotBlank) ?: return null
    if ("type" in this && string("type") != "playlist") return null
    val count = (get("items") as? JsonObject)?.count("total")
        ?: (get("tracks") as? JsonObject)?.count("total")
    return SpotifyLibraryPlaylist(id, name, count)
}

private fun JsonObject.song(): SpotifyLibrarySong? {
    // Current playlist items use item; saved songs and older playlists use track.
    val song = (get("item")?.takeUnless { it is JsonNull } ?: get("track")) as? JsonObject ?: return null
    if (flag("is_local") || song.flag("is_local")) return null
    val id = song.string("id")?.takeIf(catalogId::matches) ?: return null
    val expectedUri = "spotify:track:$id"
    if ("uri" in song && song.string("uri") != expectedUri) return null
    if ("type" in song && song.string("type") != "track") return null
    if (song.string("type") != "track" && song.string("uri") != expectedUri) return null
    val name = song.string("name")?.takeIf(String::isNotBlank) ?: return null
    val artists = (song["artists"] as? JsonArray).orEmpty()
        .mapNotNull { (it as? JsonObject)?.string("name")?.takeIf(String::isNotBlank) }
        .joinToString(" / ")
    val playable = ("is_playable" !in song || song.flag("is_playable")) &&
        (song["restrictions"] as? JsonObject).isNullOrEmpty()
    return SpotifyLibrarySong(id, name, artists, playable, coverUrl = spotifyAlbumCover(song["album"]))
}

private fun JsonObject.string(key: String) = (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content
private fun JsonObject.count(key: String) = (get(key) as? JsonPrimitive)?.intOrNull?.takeIf { it >= 0 }
private fun JsonObject.flag(key: String) = (get(key) as? JsonPrimitive)?.booleanOrNull == true

package com.weifurry.spotfurry.data.spotify

import com.weifurry.spotfurry.playplay.PlaylistScanReason
import com.weifurry.spotfurry.playplay.PlaylistScanStats
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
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

    data object SavedAlbums : SpotifyLibrarySource {
        override val webUrl = "$OPEN_SPOTIFY/collection/albums"
    }
}

internal sealed interface SpotifyLibraryEntry

internal data class SpotifyLibraryAlbum(
    val id: String,
    val name: String,
    val artists: String,
    val itemCount: Int?,
    val coverUrl: String? = null,
    val restricted: Boolean = false
) : SpotifyLibrarySource, SpotifyLibraryEntry {
    init { require(catalogId.matches(id)) }

    override val webUrl = "$OPEN_SPOTIFY/album/$id"
}

internal data class SpotifyLibraryPlaylist(
    val id: String,
    val name: String,
    val itemCount: Int?,
    val coverUrl: String? = null,
    val isPublic: Boolean? = null
) : SpotifyLibrarySource, SpotifyLibraryEntry {
    init { require(catalogId.matches(id)) }

    override val webUrl = "$OPEN_SPOTIFY/playlist/$id"
}

internal data class SpotifyLibrarySong(
    val id: String,
    val name: String,
    val artists: String,
    val playable: Boolean,
    val coverUrl: String? = null,
    val durationMs: Int? = null,
    val explicit: Boolean = false
) : SpotifyLibraryEntry {
    init { require(catalogId.matches(id)) }

    val webUrl = "$OPEN_SPOTIFY/track/$id"
    val remoteUri: String? = if (playable) "spotify:track:$id" else null
}

internal data class SpotifyLibraryQuery(
    val source: SpotifyLibrarySource = SpotifyLibrarySource.Playlists,
    val offset: Int = 0,
    val binding: LibraryBinding? = null
) {
    // Saved albums embed track pages in each row; bound the watch's JSON working set.
    val pageSize = if (source == SpotifyLibrarySource.SavedAlbums) 5 else PAGE_SIZE
    private val maxOffset = if (source == SpotifyLibrarySource.Playlists) MAX_PLAYLIST_OFFSET
        else Int.MAX_VALUE - pageSize

    init { require(offset in 0..maxOffset && offset % pageSize == 0) }

    val albumQuery = source == SpotifyLibrarySource.SavedAlbums || source is SpotifyLibraryAlbum
    val requiredScope = when (source) {
        SpotifyLibrarySource.LikedSongs, SpotifyLibrarySource.SavedAlbums -> "user-library-read"
        is SpotifyLibraryAlbum -> "" // Catalog metadata, still requires the Web session.
        SpotifyLibrarySource.Playlists, is SpotifyLibraryPlaylist -> "playlist-read-private"
    }
    val pathAndQuery = when (source) {
        SpotifyLibrarySource.Playlists -> "/me/playlists"
        SpotifyLibrarySource.LikedSongs -> "/me/tracks"
        SpotifyLibrarySource.SavedAlbums -> "/me/albums"
        is SpotifyLibraryAlbum -> "/albums/${source.id}/tracks"
        is SpotifyLibraryPlaylist -> "/playlists/${source.id}/items"
    } + "?limit=$pageSize&offset=$offset"

    val pageNumber: Int get() = offset / pageSize + 1
    fun previous() = if (offset == 0) null else copy(offset = offset - pageSize)
    fun next() = if (offset + pageSize > maxOffset) null else copy(offset = offset + pageSize)
}

internal data class SpotifyLibraryPage(
    // Keep the original slots, including removed items and repeated songs.
    val entries: List<SpotifyLibraryEntry?>,
    val total: Int?,
    val next: SpotifyLibraryQuery?,
    val binding: LibraryBinding? = null,
    val scan: PlaylistScanStats? = null
) {
    // An incomplete scan or a page of unavailable entries is not an empty library.
    val emptyFirstPage get() = entries.isEmpty() && next == null && (total == null || total == 0) && scan?.complete != false
    val limited get() = scan?.reason == PlaylistScanReason.PAGE_LIMIT
}

internal class SpotifyLibraryClient(
    private val local: LocalLibrarySource? = null,
    private val api: WebLibraryApi = SpotifyPlaybackClient()
) {
    val diagnostics = LibraryDiagnostics()
    fun accounts(session: SpotifySession) = LibraryAccounts(session.accountGeneration(), local?.generation)

    fun bind(session: SpotifySession, query: SpotifyLibraryQuery) = if (query.binding != null) query
        else query.copy(binding = accounts(session).binding(query.source.read))

    // Select once, never on a failure. Check the same binding on entry, after any
    // Web renewal and before publication. An unrelated local change doesn't break Web albums.
    private suspend fun <T> routed(
        session: SpotifySession, read: LibraryRead, expected: LibraryBinding?, current: () -> Boolean,
        send: suspend (LibraryBinding, () -> Boolean) -> Result<T>
    ): Result<T> {
        currentCoroutineContext().ensureActive()
        val owner = accounts(session)
        val binding = owner.binding(read)
        fun valid() = current() && accounts(session).binding(read) == binding
        if ((expected != null && binding != expected) || !valid()) return changed()
        val ticket = diagnostics.begin(owner, read)
        val result = send(binding, ::valid)
        currentCoroutineContext().ensureActive()
        val failure = result.exceptionOrNull()
        if (failure is kotlinx.coroutines.CancellationException) throw failure
        if (!valid()) return changed()
        diagnostics.finish(ticket, accounts(session), result)
        return result
    }

    private fun <T> changed(): Result<T> = Result.failure(SpotifySessionException("CHANGED"))

    suspend fun load(
        session: SpotifySession, query: SpotifyLibraryQuery, current: () -> Boolean = { true }
    ): Result<SpotifyLibraryPage> = routed(session, query.source.read, query.binding, current) { binding, valid ->
        val request = query.copy(binding = binding)
        val result = when (binding.origin) {
            LibraryOrigin.LOCAL -> checkNotNull(local).load(request)
            LibraryOrigin.WEB -> session.authorized(request.requiredScope) { accessToken ->
                if (!valid()) return@authorized changed()
                val body = api.libraryGet(accessToken, request).getOrElse { return@authorized Result.failure(it) }
                withContext(Dispatchers.Default) { decodeResult(request, body) }
            }
        }
        result.map { page ->
            if ((page.binding != null && page.binding != binding) ||
                (page.next?.binding != null && page.next.binding != binding)) return@routed changed()
            val next = page.next?.copy(binding = binding)
            if (next != null && next != request.next()) return@routed Result.failure(SpotifySessionException("DATA"))
            page.copy(binding = binding, next = next)
        }
    }

    suspend fun searchTracks(
        session: SpotifySession, term: String, offset: Int, liked: Boolean,
        binding: LibraryBinding?, current: () -> Boolean = { true }
    ): Result<TrackSearchPage> {
        if (liked) return load(session, SpotifyLibraryQuery(SpotifyLibrarySource.LikedSongs, offset, binding), current)
            .map { it.matchLikedSongs(term) }
        return routed(session, LibraryRead.TRACK_SEARCH, binding, current) { actual, valid ->
            when (actual.origin) {
                LibraryOrigin.LOCAL -> checkNotNull(local).searchTracks(term, offset, actual).map { page ->
                    if (page.binding != null && page.binding != actual) return@routed changed()
                    page.copy(binding = actual)
                }
                LibraryOrigin.WEB -> session.authorized("") { token ->
                    if (!valid()) return@authorized changed()
                    api.searchTracks(token, term, offset).map { page ->
                        if (page.binding != null && page.binding != actual) return@authorized changed()
                        page.copy(binding = actual)
                    }
                }
            }
        }
    }

    suspend fun searchAlbums(
        session: SpotifySession, term: String, offset: Int,
        binding: LibraryBinding?, current: () -> Boolean = { true }
    ): Result<AlbumSearchPage> = routed(session, LibraryRead.ALBUM_SEARCH, binding, current) { actual, valid ->
        when (actual.origin) {
            LibraryOrigin.LOCAL -> checkNotNull(local).searchAlbums(term, offset, actual).map { page ->
                if (page.binding != null && page.binding != actual) return@routed changed()
                page.copy(binding = actual)
            }
            LibraryOrigin.WEB -> session.authorized("") { token ->
                if (!valid()) return@authorized changed()
                api.searchAlbums(token, term, offset).map { page ->
                    if (page.binding != null && page.binding != actual) return@authorized changed()
                    page.copy(binding = actual)
                }
            }
        }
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
        require(items.size <= query.pageSize)
        require("offset" !in page || page.count("offset") == query.offset)
        if (query.albumQuery) require("limit" !in page || page.count("limit") == query.pageSize)
        val entries = items.map { element ->
            val row = element as? JsonObject ?: return@map null
            when (val source = query.source) {
                SpotifyLibrarySource.Playlists -> row.playlist()
                SpotifyLibrarySource.SavedAlbums -> row.savedAlbum()
                is SpotifyLibraryAlbum -> row.asCatalogSong()?.let { song ->
                    // Album tracks are direct, simplified tracks, not saved-track wrappers.
                    song.copy(artists = song.artists.ifBlank { source.artists },
                        coverUrl = source.coverUrl ?: song.coverUrl, playable = song.playable && !source.restricted)
                }
                SpotifyLibrarySource.LikedSongs, is SpotifyLibraryPlaylist -> row.song()
            }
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

private fun JsonObject.artistNames() = (get("artists") as? JsonArray).orEmpty()
    .mapNotNull { (it as? JsonObject)?.string("name")?.takeIf(String::isNotBlank) }
    .joinToString(" / ")

private fun JsonObject.savedAlbum() = (get("album") as? JsonObject)?.albumMetadata()

internal fun JsonObject.asCatalogAlbum(): SpotifyLibraryAlbum? {
    // A direct search row has no saved-album wrapper to identify its kind.
    if (flag("is_local") || ("type" !in this && "uri" !in this)) return null
    return albumMetadata()
}

private fun JsonObject.albumMetadata(): SpotifyLibraryAlbum? {
    val album = this
    val id = album.string("id")?.takeIf(catalogId::matches) ?: return null
    if ("type" in album && album.string("type") != "album") return null
    if ("uri" in album && album.string("uri") != "spotify:album:$id") return null
    val name = album.string("name")?.takeIf(String::isNotBlank) ?: return null
    val count = album.count("total_tracks") ?: (album["tracks"] as? JsonObject)?.count("total")
    // Embedded tracks need not be complete. Keep no raw album, nested items or next URLs.
    return SpotifyLibraryAlbum(id, name, album.artistNames(), count, spotifyAlbumCover(album),
        restricted = !(album["restrictions"] as? JsonObject).isNullOrEmpty() ||
            ("is_playable" in album && !album.flag("is_playable")))
}

private fun JsonObject.playlist(): SpotifyLibraryPlaylist? {
    val id = string("id")?.takeIf(catalogId::matches) ?: return null
    val name = string("name")?.takeIf(String::isNotBlank) ?: return null
    if ("type" in this && string("type") != "playlist") return null
    val count = (get("items") as? JsonObject)?.count("total")
        ?: (get("tracks") as? JsonObject)?.count("total")
    val visibility = (get("public") as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull
    return SpotifyLibraryPlaylist(id, name, count, coverUrl = spotifyAlbumCover(this), isPublic = visibility)
}

private fun JsonObject.song(): SpotifyLibrarySong? {
    // Current playlist items use item; saved songs and older playlists use track.
    val song = (get("item")?.takeUnless { it is JsonNull } ?: get("track")) as? JsonObject ?: return null
    if (flag("is_local")) return null
    return song.asCatalogSong()
}

internal fun JsonObject.asCatalogSong(): SpotifyLibrarySong? {
    val song = this
    if (song.flag("is_local")) return null
    val id = song.string("id")?.takeIf(catalogId::matches) ?: return null
    val expectedUri = "spotify:track:$id"
    if ("uri" in song && song.string("uri") != expectedUri) return null
    if ("type" in song && song.string("type") != "track") return null
    if (song.string("type") != "track" && song.string("uri") != expectedUri) return null
    val name = song.string("name")?.takeIf(String::isNotBlank) ?: return null
    val artists = song.artistNames()
    val playable = ("is_playable" !in song || song.flag("is_playable")) &&
        (song["restrictions"] as? JsonObject).isNullOrEmpty()
    return SpotifyLibrarySong(
        id, name, artists, playable, coverUrl = spotifyAlbumCover(song["album"]),
        durationMs = song.count("duration_ms")?.takeIf { it > 0 },
        explicit = song.flag("explicit")
    )
}

private fun JsonObject.string(key: String) = (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content
private fun JsonObject.count(key: String) = (get(key) as? JsonPrimitive)?.intOrNull?.takeIf { it >= 0 }
private fun JsonObject.flag(key: String) = (get(key) as? JsonPrimitive)?.booleanOrNull == true

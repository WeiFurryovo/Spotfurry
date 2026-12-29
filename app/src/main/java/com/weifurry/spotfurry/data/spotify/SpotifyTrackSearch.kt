package com.weifurry.spotfurry.data.spotify

import java.net.URLEncoder
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull

internal const val MAX_SEARCH_TEXT = 80
internal const val SEARCH_LIMIT = 10
internal const val LAST_SEARCH_OFFSET = 1000 - SEARCH_LIMIT

internal sealed interface MusicSearchPage {
    val nextOffset: Int?
    val binding: LibraryBinding?
}
internal data class TrackSearchPage(
    val songs: List<SpotifyLibrarySong>, override val nextOffset: Int?, override val binding: LibraryBinding? = null
) : MusicSearchPage
internal data class AlbumSearchPage(
    val albums: List<SpotifyLibraryAlbum>, override val nextOffset: Int?, override val binding: LibraryBinding? = null
) : MusicSearchPage

// The liked-songs transport receives only a page number, never the search term.
internal fun SpotifyLibraryPage.matchLikedSongs(term: String): TrackSearchPage {
    val words = term.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
    val songs = entries.filterIsInstance<SpotifyLibrarySong>().filter { song ->
        words.all { song.name.contains(it, ignoreCase = true) || song.artists.contains(it, ignoreCase = true) }
    }
    return TrackSearchPage(songs, next?.offset, binding)
}

private fun checkSearchOffset(offset: Int) {
    require(offset in 0..LAST_SEARCH_OFFSET && offset % SEARCH_LIMIT == 0)
}

internal fun trackSearchPath(text: String, offset: Int): String = searchPath(text, offset, "track")
internal fun albumSearchPath(text: String, offset: Int): String = searchPath(text, offset, "album")

private fun searchPath(text: String, offset: Int, type: String): String {
    checkSearchOffset(offset)
    val query = text.trim()
    require(query.length in 1..MAX_SEARCH_TEXT && text.none(Char::isISOControl) && Charsets.UTF_8.newEncoder().canEncode(query))
    val encoded = URLEncoder.encode(query, "UTF-8").replace("+", "%20").replace("*", "%2A").replace("%7E", "~")
    return "/search?q=$encoded&type=$type&limit=$SEARCH_LIMIT&offset=$offset"
}

internal fun decodeTrackSearch(body: String, offset: Int): TrackSearchPage =
    decodeSearch(body, offset, "tracks") { items, nextOffset ->
        val songs = items.mapNotNull { (it as? JsonObject)?.asCatalogSong() }.distinctBy { it.id }
        TrackSearchPage(songs, nextOffset)
    }

internal fun decodeAlbumSearch(body: String, offset: Int): AlbumSearchPage =
    decodeSearch(body, offset, "albums") { items, nextOffset ->
        val albums = items.mapNotNull { (it as? JsonObject)?.asCatalogAlbum() }.distinctBy { it.id }
        AlbumSearchPage(albums, nextOffset)
    }

private inline fun <T> decodeSearch(
    body: String,
    offset: Int,
    key: String,
    buildPage: (JsonArray, Int?) -> T
): T = try {
    checkSearchOffset(offset)
    val root = Json.parseToJsonElement(body) as? JsonObject
    val page = requireNotNull(root?.get(key) as? JsonObject)
    val items = requireNotNull(page["items"] as? JsonArray)
    require(items.size <= SEARCH_LIMIT)
    require("offset" !in page || page["offset"] == JsonPrimitive(offset))
    require("limit" !in page || page["limit"] == JsonPrimitive(SEARCH_LIMIT))
    val total = page["total"]?.let {
        require(it is JsonPrimitive && !it.isString)
        requireNotNull(it.intOrNull).also { count -> require(count >= 0) }
    }
    // Treat next only as a signal; advance the requested window even if every row was filtered.
    val more = when (val next = page["next"]) {
        null -> total != null
        JsonNull -> false
        else -> {
            require(next is JsonPrimitive && next.isString)
            next.content.isNotBlank()
        }
    }
    val nextOffset = (offset + SEARCH_LIMIT).takeIf { more && it <= LAST_SEARCH_OFFSET && (total == null || it < total) }
    buildPage(items, nextOffset)
} catch (_: IllegalArgumentException) {
    // JSON parser exceptions may contain the user's response body.
    throw SpotifySessionException("DATA")
}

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

internal data class TrackSearchPage(val songs: List<SpotifyLibrarySong>, val nextOffset: Int?)

private fun checkSearchOffset(offset: Int) {
    require(offset in 0..LAST_SEARCH_OFFSET && offset % SEARCH_LIMIT == 0)
}

internal fun trackSearchPath(text: String, offset: Int): String {
    checkSearchOffset(offset)
    val query = text.trim()
    require(query.length in 1..MAX_SEARCH_TEXT && text.none(Char::isISOControl) && Charsets.UTF_8.newEncoder().canEncode(query))
    val encoded = URLEncoder.encode(query, "UTF-8").replace("+", "%20").replace("*", "%2A").replace("%7E", "~")
    return "/search?q=$encoded&type=track&limit=$SEARCH_LIMIT&offset=$offset"
}

internal fun decodeTrackSearch(body: String, offset: Int): TrackSearchPage = try {
    checkSearchOffset(offset)
    val root = Json.parseToJsonElement(body) as? JsonObject
    val tracks = requireNotNull(root?.get("tracks") as? JsonObject)
    val items = requireNotNull(tracks["items"] as? JsonArray)
    require(items.size <= SEARCH_LIMIT)
    require("offset" !in tracks || tracks["offset"] == JsonPrimitive(offset))
    require("limit" !in tracks || tracks["limit"] == JsonPrimitive(SEARCH_LIMIT))
    val total = tracks["total"]?.let {
        require(it is JsonPrimitive && !it.isString)
        requireNotNull(it.intOrNull).also { count -> require(count >= 0) }
    }
    // Treat next only as a signal; advance the requested window even if every row was filtered.
    val more = when (val next = tracks["next"]) {
        null -> total != null
        JsonNull -> false
        else -> {
            require(next is JsonPrimitive && next.isString)
            next.content.isNotBlank()
        }
    }
    val nextOffset = (offset + SEARCH_LIMIT).takeIf { more && it <= LAST_SEARCH_OFFSET && (total == null || it < total) }
    val songs = items.mapNotNull { (it as? JsonObject)?.asCatalogSong() }.distinctBy { it.id }
    TrackSearchPage(songs, nextOffset)
} catch (_: IllegalArgumentException) {
    // JSON parser exceptions may contain the user's response body.
    throw SpotifySessionException("DATA")
}

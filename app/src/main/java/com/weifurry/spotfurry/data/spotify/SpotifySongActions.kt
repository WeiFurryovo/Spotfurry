package com.weifurry.spotfurry.data.spotify

import java.net.URLEncoder
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

private val catalogKey = Regex("[a-zA-Z0-9]{22}")

internal fun checkedTrackUri(trackUrl: String): String {
    require(isSpotifyTrackPage(trackUrl))
    return "spotify:track:${trackUrl.substringAfterLast('/')}"
}

internal fun encodedTrack(trackUrl: String): String = URLEncoder.encode(checkedTrackUri(trackUrl), "UTF-8")

internal fun playlistItemsPath(playlistId: String): String {
    require(catalogKey.matches(playlistId))
    return "/playlists/$playlistId/items"
}

internal fun decodeQueue(body: String): List<SpotifyLibrarySong> {
    val data = try {
        Json.parseToJsonElement(body) as? JsonObject
    } catch (_: IllegalArgumentException) {
        null
    }
    val rows = data?.get("queue") as? JsonArray ?: throw SpotifySessionException("DATA")
    // Do not merge repeated tracks. An episode or a local file is not an actionable Spotify song.
    return rows.take(50).mapNotNull { (it as? JsonObject)?.asCatalogSong() }
}

internal fun spotifyEntityPage(kind: String, id: String?): String? {
    if (kind != "album" && kind != "artist") return null
    return id?.takeIf(catalogKey::matches)?.let { "https://open.spotify.com/$kind/$it" }
}

internal fun JsonElement?.albumPage(): String? {
    val id = (this as? JsonObject)?.get("id") as? JsonPrimitive
    return spotifyEntityPage("album", id?.takeIf { it.isString }?.content)
}

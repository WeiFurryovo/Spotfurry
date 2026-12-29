package com.weifurry.spotfurry.data.spotify

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull

private val coverImage = Regex("https://i\\.scdn\\.co/image/[0-9a-fA-F]{40}")
private val trackPage = Regex("https://open\\.spotify\\.com/track/[a-zA-Z0-9]{22}")

internal fun isSpotifyCoverUrl(url: String) = coverImage.matches(url)
internal fun isSpotifyTrackPage(url: String) = trackPage.matches(url)

internal fun spotifyTrackPage(id: String?, uri: String?, type: String?): String? {
    if (type != null && type != "track") return null
    val trackId = id ?: uri?.removePrefix("spotify:track:") ?: return null
    if (uri != null && uri != "spotify:track:$trackId") return null
    return "https://open.spotify.com/track/$trackId".takeIf(::isSpotifyTrackPage)
}

/** Only the explicit album or playlist images array is eligible. Prefer the smallest variant covering a watch at 2x density. */
internal fun spotifyAlbumCover(album: JsonElement?): String? {
    val images = (album as? JsonObject)?.get("images") as? JsonArray ?: return null
    var best: String? = null
    var bestRank = Int.MAX_VALUE
    for (entry in images) {
        val image = entry as? JsonObject ?: continue
        val url = (image["url"] as? JsonPrimitive)?.content ?: continue
        if (!isSpotifyCoverUrl(url)) continue
        val width = (image["width"] as? JsonPrimitive)?.intOrNull
        val height = (image["height"] as? JsonPrimitive)?.intOrNull
        if (height != null && height !in 1..MAX_COVER_EDGE) continue
        val edge = width ?: height
        val rank = when {
            edge == null -> Int.MAX_VALUE - 1
            edge !in 1..MAX_COVER_EDGE -> continue
            edge >= 160 -> edge
            else -> MAX_COVER_EDGE + (160 - edge)
        }
        if (rank < bestRank) {
            best = url
            bestRank = rank
        }
    }
    return best
}

internal const val MAX_COVER_EDGE = 1024

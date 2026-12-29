package com.weifurry.spotfurry.data.spotify

import com.weifurry.spotfurry.playback.DeviceCheck
import com.weifurry.spotfurry.playback.RemoteDevice
import java.net.URLEncoder
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement

internal class SpotifyPlaybackClient(
    private val json: Json =
        Json {
            ignoreUnknownKeys = true
        },
    private val dispatcher: CoroutineDispatcher = Dispatchers.IO
) : WebLibraryApi {
    suspend fun currentPlayback(accessToken: String): Result<SpotifyPlaybackSnapshot?> =
        runCatching {
            require(accessToken.isNotBlank()) { "缺少 Spotify access token" }

            val response =
                requestSpotifyApi(
                    accessToken = accessToken,
                    method = "GET",
                    pathAndQuery = "/me/player"
                )
            if (response.statusCode == HTTP_NO_CONTENT) {
                return@runCatching null
            }
            decodePlayback(response.body)
        }.mapFailure("无法读取 Spotify 当前播放")

    override suspend fun libraryGet(
        accessToken: String,
        query: SpotifyLibraryQuery
    ): Result<String> =
        runCatching {
            // Only a locally constructed, validated query can supply a library path.
            requestSpotifyApi(accessToken, "GET", query.pathAndQuery).body
        }.mapFailure("无法读取音乐库")

    override suspend fun searchTracks(
        accessToken: String,
        text: String,
        offset: Int
    ): Result<TrackSearchPage> = searchCatalog(accessToken, text, offset, ::trackSearchPath, ::decodeTrackSearch)

    override suspend fun searchAlbums(
        accessToken: String,
        text: String,
        offset: Int
    ): Result<AlbumSearchPage> = searchCatalog(accessToken, text, offset, ::albumSearchPath, ::decodeAlbumSearch)

    private suspend fun <T> searchCatalog(
        accessToken: String,
        text: String,
        offset: Int,
        path: (String, Int) -> String,
        decode: (String, Int) -> T
    ): Result<T> = try {
        require(accessToken.isNotBlank())
        val body = requestSpotifyApi(accessToken, "GET", path(text, offset)).body
        Result.success(withContext(dispatcher) { decode(body, offset) })
    } catch (error: Exception) {
        // Transport exceptions can contain a query URL. Keep only typed, redacted errors
        // so the session can distinguish a 401, throttling and a malformed response.
        when (error) {
            is CancellationException -> throw error
            is SpotifyApiException, is SpotifySessionException -> Result.failure(error)
            else -> Result.failure(SpotifySessionException("NETWORK"))
        }
    }

    // Only the active user's queue, never the audio stream. Keep responses off the main thread.
    suspend fun upcoming(accessToken: String): Result<List<SpotifyLibrarySong>> = runCatching {
        val body = requestSpotifyApi(accessToken, "GET", "/me/player/queue").body
        withContext(dispatcher) { decodeQueue(body) }
    }.mapFailure("无法读取队列")

    suspend fun isSaved(accessToken: String, trackUrl: String): Result<Boolean> = runCatching {
        val path = "/me/library/contains?uris=${encodedTrack(trackUrl)}"
        val saved = requestSpotifyApi(accessToken, "GET", path).body
        json.decodeFromString<List<Boolean>>(saved).single()
    }.mapFailure("无法读取收藏状态")

    suspend fun saveTrack(accessToken: String, trackUrl: String): Result<Unit> = runCatching {
        requestSpotifyApi(accessToken, "PUT", "/me/library?uris=${encodedTrack(trackUrl)}")
        Unit
    }.mapFailure("无法添加到已点赞的歌曲")

    suspend fun addToPlaylist(accessToken: String, trackUrl: String, playlistId: String): Result<Unit> = runCatching {
        val path = playlistItemsPath(playlistId)
        val uri = checkedTrackUri(trackUrl)
        requestSpotifyApi(accessToken, "POST", path, """{"uris":["$uri"]}""")
        Unit
    }.mapFailure("无法加入歌单")

    suspend fun checkDevice(accessToken: String): Result<DeviceCheck> = runCatching {
        val response = requestSpotifyApi(accessToken, "GET", "/me/player/devices")
        if (response.statusCode == HTTP_NO_CONTENT) DeviceCheck.Inactive else decodeDevices(response.body)
    }.mapFailure("无法检查播放设备")

    internal fun decodeDevices(body: String): DeviceCheck {
        val devices = json.decodeFromString<AvailableDevices>(body).devices
        val active = devices.filter { it.active == true }
        if (active.isEmpty()) return DeviceCheck.Inactive
        val device = active.singleOrNull() ?: return DeviceCheck.Unconfirmed
        if (device.restricted == true) return DeviceCheck.Restricted
        val target = device.remoteTarget() ?: return DeviceCheck.Unconfirmed
        return DeviceCheck.Active(target)
    }

    private fun SpotifyPlaybackDevice.remoteTarget(): RemoteDevice? {
        if (active != true || restricted != false) return null
        val key = id?.takeIf { it.length in 1..256 && it.none(Char::isWhitespace) && it.none(Char::isISOControl) }
            ?: return null
        return RemoteDevice(key, name?.trim()?.take(80)?.ifEmpty { null } ?: "Spotify 设备")
    }

    suspend fun playTrack(accessToken: String, uri: String, target: RemoteDevice): Result<Unit> = runCatching {
        require(TRACK_URI.matches(uri))
        requestSpotifyApi(accessToken, "PUT", devicePath("/me/player/play", target), """{"uris":["$uri"]}""")
        Unit
    }.mapFailure("无法点播")

    internal fun devicePath(path: String, device: RemoteDevice): String {
        require(device.id.isNotBlank())
        val separator = if ('?' in path) '&' else '?'
        return "$path${separator}device_id=${URLEncoder.encode(device.id, "UTF-8")}"
    }

    suspend fun resume(accessToken: String, target: RemoteDevice): Result<Unit> =
        sendPlaybackCommand(
            accessToken = accessToken,
            target = target,
            method = "PUT",
            pathAndQuery = "/me/player/play",
            errorPrefix = "无法继续 Spotify 播放"
        )

    suspend fun pause(accessToken: String, target: RemoteDevice): Result<Unit> =
        sendPlaybackCommand(
            accessToken = accessToken,
            target = target,
            method = "PUT",
            pathAndQuery = "/me/player/pause",
            errorPrefix = "无法暂停 Spotify 播放"
        )

    suspend fun skipNext(accessToken: String, target: RemoteDevice): Result<Unit> =
        sendPlaybackCommand(
            accessToken = accessToken,
            target = target,
            method = "POST",
            pathAndQuery = "/me/player/next",
            errorPrefix = "无法切到 Spotify 下一首"
        )

    suspend fun skipPrevious(accessToken: String, target: RemoteDevice): Result<Unit> =
        sendPlaybackCommand(
            accessToken = accessToken,
            target = target,
            method = "POST",
            pathAndQuery = "/me/player/previous",
            errorPrefix = "无法回到 Spotify 上一首"
        )

    suspend fun setVolume(
        accessToken: String,
        target: RemoteDevice,
        volumePercent: Int
    ): Result<Unit> =
        sendPlaybackCommand(
            accessToken = accessToken,
            target = target,
            method = "PUT",
            pathAndQuery = "/me/player/volume?volume_percent=${volumePercent.coerceIn(0, 100)}",
            errorPrefix = "无法调整 Spotify 音量"
        )

    suspend fun setShuffle(
        accessToken: String,
        target: RemoteDevice,
        enabled: Boolean
    ): Result<Unit> =
        sendPlaybackCommand(
            accessToken = accessToken,
            target = target,
            method = "PUT",
            pathAndQuery = "/me/player/shuffle?state=$enabled",
            errorPrefix = "无法切换 Spotify 随机播放"
        )

    suspend fun setRepeatMode(
        accessToken: String,
        target: RemoteDevice,
        repeatMode: SpotifyRepeatMode
    ): Result<Unit> =
        sendPlaybackCommand(
            accessToken = accessToken,
            target = target,
            method = "PUT",
            pathAndQuery = "/me/player/repeat?state=${repeatMode.apiValue}",
            errorPrefix = "无法切换 Spotify 重复播放"
        )

    internal fun decodePlayback(body: String): SpotifyPlaybackSnapshot? =
        json.decodeFromString<SpotifyPlaybackResponse>(body).toSnapshot()

    private fun SpotifyPlaybackResponse.toSnapshot(): SpotifyPlaybackSnapshot? {
        val currentItem = item ?: return null
        val title = currentItem.name.trim().ifBlank { return null }
        val durationMs = currentItem.durationMs.coerceAtLeast(0)
        val durationSeconds = (durationMs / 1000L).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        val progress = progressMs?.takeIf { durationMs > 0 && it >= 0 }
            ?.let { (it.toFloat() / durationMs.toFloat()).coerceAtMost(1f) }

        val page = if (currentItem.isLocal == true) null
            else spotifyTrackPage(currentItem.id, currentItem.uri, currentItem.type)

        return SpotifyPlaybackSnapshot(
            id = currentItem.uri ?: currentItem.id?.let { "spotify:$it" } ?: "spotify:$title",
            title = title,
            artist = currentItem.artistLabel(),
            durationSeconds = durationSeconds,
            progress = progress,
            positionMs = progressMs?.takeIf { durationMs > 0 && it >= 0 }?.coerceAtMost(durationMs),
            isPlaying = isPlaying,
            shuffleEnabled = shuffleState,
            repeatMode = repeatState.toSpotifyRepeatMode(),
            restricted = device?.restricted == true,
            target = device?.remoteTarget(),
            disallowed = actions?.disallows.orEmpty().filterValues { it == true }.keys,
            volumePercent = device?.takeIf { it.supportsVolume && it.restricted != true }
                ?.volumePercent?.takeIf { it in 0..100 },
            deviceName = device?.name?.trim().orEmpty().ifBlank { null },
            coverUrl = page?.let { spotifyAlbumCover(currentItem.album) },
            webUrl = page,
            albumUrl = page?.let { currentItem.album.albumPage() },
            artistUrl = page?.let { spotifyEntityPage("artist", currentItem.artists.firstOrNull()?.id) }
        )
    }

    private fun SpotifyPlaybackItem.artistLabel(): String =
        artists
            .mapNotNull { it.name?.trim()?.takeIf(String::isNotBlank) }
            .joinToString(" / ")
            .ifBlank { "Spotify" }

    private suspend fun sendPlaybackCommand(
        accessToken: String,
        target: RemoteDevice,
        method: String,
        pathAndQuery: String,
        errorPrefix: String
    ): Result<Unit> =
        runCatching {
            require(accessToken.isNotBlank()) { "缺少 Spotify access token" }
            requestSpotifyApi(
                accessToken = accessToken,
                method = method,
                pathAndQuery = devicePath(pathAndQuery, target)
            )
            Unit
        }.mapFailure(errorPrefix)

    private suspend fun requestSpotifyApi(
        accessToken: String,
        method: String,
        pathAndQuery: String,
        payload: String? = null
    ): SpotifyApiResponse =
        withContext(dispatcher) {
            cooldown.checkAllowed()
            val connection =
                (URL("$SPOTIFY_API_BASE$pathAndQuery").openConnection() as HttpURLConnection)
            try {
                connection.requestMethod = method
                connection.useCaches = false
                connection.instanceFollowRedirects = false
                connection.connectTimeout = CONNECTION_TIMEOUT_MS
                connection.readTimeout = CONNECTION_TIMEOUT_MS
                connection.setRequestProperty("accept", "application/json")
                connection.setRequestProperty("authorization", "Bearer $accessToken")

                if (payload != null) {
                    val bytes = payload.toByteArray(Charsets.UTF_8)
                    connection.setRequestProperty("Content-Type", "application/json")
                    connection.doOutput = true
                    connection.setFixedLengthStreamingMode(bytes.size)
                    connection.outputStream.use { it.write(bytes) }
                }
                val statusCode = connection.responseCode
                if (statusCode !in 200..299) {
                    if (statusCode == 429) cooldown.onRateLimited(connection.getHeaderField("Retry-After"))
                    val denial = if (statusCode == 403) {
                        val raw = runCatching { connection.errorStream?.readBounded(8192) }.getOrNull()
                        denialFor(raw.orEmpty(), connection.getHeaderField("WWW-Authenticate"))
                    } else Denial.UNKNOWN
                    throw SpotifyApiException(statusCode, denial)
                }
                val body = if (statusCode == HTTP_NO_CONTENT || method != "GET") ""
                    else connection.inputStream.readBounded(1_048_576)
                SpotifyApiResponse(statusCode, body)
            } finally {
                connection.disconnect()
            }
        }

    private fun InputStream.readBounded(limit: Int): String = bufferedReader(Charsets.UTF_8).use { reader ->
        val result = StringBuilder()
        val buffer = CharArray(4096)
        while (true) {
            val n = reader.read(buffer)
            if (n < 0) break
            if (n > limit - result.length) throw java.io.IOException("Response too large")
            result.append(buffer, 0, n)
        }
        result.toString()
    }

    private fun <T> Result<T>.mapFailure(prefix: String): Result<T> =
        fold(
            onSuccess = { Result.success(it) },
            onFailure = {
                if (it is CancellationException) throw it
                Result.failure(IllegalStateException(prefix, it))
            }
        )

    private companion object {
        val TRACK_URI = Regex("spotify:track:[a-zA-Z0-9]{22}")
        val cooldown = PlaybackCooldown()
        const val SPOTIFY_API_BASE = "https://api.spotify.com/v1"
        const val CONNECTION_TIMEOUT_MS = 10_000
        const val HTTP_NO_CONTENT = 204
    }
}

private data class SpotifyApiResponse(
    val statusCode: Int,
    val body: String
)

internal data class SpotifyPlaybackSnapshot(
    val id: String,
    val title: String,
    val artist: String,
    val durationSeconds: Int,
    val progress: Float?,
    val positionMs: Long?,
    val restricted: Boolean,
    val isPlaying: Boolean,
    val shuffleEnabled: Boolean,
    val repeatMode: SpotifyRepeatMode,
    val volumePercent: Int?,
    val deviceName: String?,
    val disallowed: Set<String> = emptySet(),
    val coverUrl: String? = null,
    val webUrl: String? = null,
    val target: RemoteDevice? = null,
    val albumUrl: String? = null,
    val artistUrl: String? = null
)

internal enum class SpotifyRepeatMode(val apiValue: String) {
    Off("off"),
    Context("context"),
    Track("track")
}

internal class SpotifyApiException(val statusCode: Int, val denial: Denial = Denial.UNKNOWN) : IllegalStateException("Spotify API $statusCode")

internal class PlaybackCooldown(private val nowMs: () -> Long = { System.nanoTime() / 1_000_000L }) {
    @Volatile private var blockedUntil = Long.MIN_VALUE

    @Synchronized fun onRateLimited(header: String?) {
        val seconds = header?.trim()?.toLongOrNull()?.takeIf { it >= 0 } ?: 30L
        val duration = seconds.coerceIn(1L, Int.MAX_VALUE.toLong()) * 1000L
        blockedUntil = maxOf(blockedUntil, nowMs() + duration)
    }

    fun checkAllowed() {
        if (nowMs() < blockedUntil) throw SpotifyApiException(429)
    }
}

@Serializable
private data class SpotifyPlaybackResponse(
    @SerialName("is_playing") val isPlaying: Boolean = false,
    @SerialName("progress_ms") val progressMs: Long? = null,
    @SerialName("shuffle_state") val shuffleState: Boolean = false,
    @SerialName("repeat_state") val repeatState: String = "off",
    val item: SpotifyPlaybackItem? = null,
    val device: SpotifyPlaybackDevice? = null,
    val actions: PlaybackActions? = null
)

@Serializable
private data class PlaybackActions(val disallows: Map<String, Boolean?>? = null)

@Serializable
private data class SpotifyPlaybackItem(
    val id: String? = null,
    val uri: String? = null,
    val name: String = "",
    @SerialName("duration_ms") val durationMs: Long = 0,
    val artists: List<SpotifyNamedEntity> = emptyList(),
    val type: String? = null,
    @SerialName("is_local") val isLocal: Boolean? = null,
    val album: JsonElement? = null
)

@Serializable
private data class SpotifyNamedEntity(
    val id: String? = null,
    val name: String? = null
)

@Serializable
private data class AvailableDevices(val devices: List<SpotifyPlaybackDevice>)

@Serializable
private data class SpotifyPlaybackDevice(
    val id: String? = null,
    @SerialName("is_active") val active: Boolean? = null,
    val name: String? = null,
    @SerialName("volume_percent") val volumePercent: Int? = null,
    @SerialName("supports_volume") val supportsVolume: Boolean = false,
    @SerialName("is_restricted") val restricted: Boolean? = null
)

private fun String.toSpotifyRepeatMode(): SpotifyRepeatMode =
    when (lowercase()) {
        "context" -> SpotifyRepeatMode.Context
        "track" -> SpotifyRepeatMode.Track
        else -> SpotifyRepeatMode.Off
    }

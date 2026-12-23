package com.weifurry.spotfurry.spotifywidevine

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull

internal data class WidevinePlaybackFile(
    val fileIdHex: String,
    val format: Int,
    val bitrate: Int,
    val formatKey: String
)

internal data class TrackPlaybackMediaInfo(
    val name: String,
    val durationMs: Long,
    val mp4Files: List<WidevinePlaybackFile>
) {
    /**
     * Widevine only accepts CENC MP4 (`file_ids_mp4`), never CBCS (`file_ids_mp4_cbcs`).
     * Picks the lowest bitrate in `file_ids_mp4` so Free accounts always get a playable stream
     * with minimal bandwidth and RAM overhead on Wear OS.
     */
    fun selectCencForWidevine(): WidevinePlaybackFile? =
        mp4Files
            .filter { it.formatKey == "file_ids_mp4" }
            .minByOrNull { it.bitrate }
}

internal data class StorageResolveResponse(
    val result: Int,
    val cdnUrls: List<String>,
    val fileId: ByteArray
) {
    val isCdn: Boolean get() = result == 0
}

internal data class ResolvedWidevineTrack(
    val trackUri: String,
    val fileIdHex: String,
    val bitrate: Int,
    val durationMs: Long,
    val manifestUri: String,
    val audioUri: String,
    val rewrittenM3u8: String,
    val cdnUrls: List<String>
)

/**
 * Resolves Spotify track metadata (`track-playback/v1/media`), sneaktables HLS playlist,
 * and CDN URLs (`storage-resolve`) for Android Media3 Widevine playback.
 */
internal class SpotifyWidevineMediaClient(
    private val sessionClient: SpotifyWebSessionClient,
    private val transport: WidevineHttpTransport = DefaultWidevineHttpTransport,
    private val spClientBase: String = DEFAULT_SPCLIENT_BASE
) {
    fun resolveTrack(trackIdOrUri: String): ResolvedWidevineTrack {
        val canonicalUri = normalizeSpotifyTrackUri(trackIdOrUri)
        val session = sessionClient.ensureSession()
        val headers = sessionClient.spClientHeaders(session)

        val media = fetchTrackPlaybackMedia(canonicalUri, headers)
        val selectedFile =
            media.selectCencForWidevine()
                ?: throw IllegalStateException("该曲目未提供 Widevine CENC MP4 音频流")

        val rawM3u8 = fetchHlsManifest(selectedFile.fileIdHex, headers)
        val storage = resolveAudioStorage(selectedFile.fileIdHex, headers)
        val httpsUrls = storage.cdnUrls.filter { it.startsWith("https://") }
        if (httpsUrls.isEmpty()) {
            throw IllegalStateException("storage-resolve 未返回可用的 HTTPS 音频地址（result=${storage.result}）")
        }

        val manifestUri = WidevineMediaUri.manifest(selectedFile.fileIdHex)
        val audioUri = WidevineMediaUri.audio(selectedFile.fileIdHex)
        val rewritten = WidevineHlsRewriter.rewriteForExoPlayer(rawM3u8, audioUri)

        return ResolvedWidevineTrack(
            trackUri = canonicalUri,
            fileIdHex = selectedFile.fileIdHex,
            bitrate = selectedFile.bitrate,
            durationMs = media.durationMs,
            manifestUri = manifestUri,
            audioUri = audioUri,
            rewrittenM3u8 = rewritten,
            cdnUrls = httpsUrls
        )
    }

    internal fun fetchTrackPlaybackMedia(
        canonicalUri: String,
        headers: Map<String, String>
    ): TrackPlaybackMediaInfo {
        val url =
            "$spClientBase/track-playback/v1/media/$canonicalUri" +
                "?manifestFileFormat=file_ids_mp4&manifestFileFormat=file_ids_mp4_cbcs"
        val reply =
            transport.get(
                url = url,
                headers = headers + ("Accept" to "application/json"),
                timeoutMs = 12_000
            )
        if (reply.status == 401) {
            throw WidevineSessionExpiredException("Spotify 网页会话已过期（track-playback HTTP 401），请重新导入 sp_dc")
        }
        if (reply.status != 200) {
            throw IllegalStateException("获取曲目播放清单失败（track-playback HTTP ${reply.status}）")
        }
        return parseTrackPlaybackMediaJson(reply.bodyUtf8(), canonicalUri)
    }

    internal fun fetchHlsManifest(
        fileIdHex: String,
        headers: Map<String, String>
    ): String {
        val url = "$spClientBase/sneaktables/v2/hls/1/$fileIdHex/audio.m3u8"
        val reply =
            transport.get(
                url = url,
                headers = headers + ("Accept" to "application/vnd.apple.mpegurl"),
                timeoutMs = 12_000
            )
        if (reply.status == 401) {
            throw WidevineSessionExpiredException("Spotify 网页会话已过期（sneaktables HTTP 401）")
        }
        if (reply.status != 200) {
            throw IllegalStateException("获取 HLS 播放清单失败（sneaktables HTTP ${reply.status}）")
        }
        return reply.bodyUtf8()
    }

    internal fun resolveAudioStorage(
        fileIdHex: String,
        headers: Map<String, String>
    ): StorageResolveResponse {
        val paths =
            listOf(
                "/storage-resolve/files/audio/interactive/$fileIdHex",
                "/storage-resolve/v2/files/audio/interactive/$fileIdHex"
            )
        var lastStatus = 0
        for (path in paths) {
            val reply =
                transport.get(
                    url = "$spClientBase$path",
                    headers = headers,
                    timeoutMs = 12_000
                )
            if (reply.status == 200) {
                return parseStorageResolveProtobuf(reply.body)
            }
            if (reply.status == 401) {
                throw WidevineSessionExpiredException("Spotify 网页会话已过期（storage-resolve HTTP 401）")
            }
            lastStatus = reply.status
            if (reply.status != 404) break
        }
        throw IllegalStateException("获取加密音频地址失败（storage-resolve HTTP $lastStatus）")
    }

    companion object {
        const val DEFAULT_SPCLIENT_BASE = "https://spclient.wg.spotify.com"
        private val HEX_FILE_ID_REGEX = Regex("^(?:[0-9a-fA-F]{2})+$")
        private val json = Json { ignoreUnknownKeys = true }

        fun normalizeSpotifyTrackUri(trackIdOrUri: String): String {
            val trimmed = trackIdOrUri.trim()
            val isEpisode =
                trimmed.startsWith("spotify:episode:") || trimmed.contains("/episode/")
            val id =
                trimmed
                    .substringAfterLast(':')
                    .substringAfterLast('/')
                    .substringBefore('?')
                    .trim()
            require(id.isNotEmpty()) { "无效的 Spotify 曲目 URI" }
            return "spotify:${if (isEpisode) "episode" else "track"}:$id"
        }

        fun parseTrackPlaybackMediaJson(body: String, canonicalUri: String): TrackPlaybackMediaInfo {
            val root = json.parseToJsonElement(body).jsonObject
            val mediaObj =
                root["media"] as? JsonObject
                    ?: throw IllegalStateException("track-playback 响应缺少 media 字段")
            val itemObj =
                extractMediaItem(mediaObj, canonicalUri)
                    ?: throw IllegalStateException("track-playback 响应缺少可播放曲目条目")

            val metadata = itemObj["metadata"] as? JsonObject
            val manifest = itemObj["manifest"] as? JsonObject
            val name = (metadata?.get("name") as? JsonPrimitive)?.contentOrNull.orEmpty()
            val durationMs = parseLenientLong(metadata?.get("duration") as? JsonPrimitive)

            val files = mutableListOf<WidevinePlaybackFile>()
            if (manifest != null) {
                for ((formatKey, element) in manifest) {
                    if (!formatKey.startsWith("file_ids_mp4")) continue
                    val list = element as? JsonArray ?: continue
                    for (entry in list) {
                        val fileObj = entry as? JsonObject ?: continue
                        val fileId =
                            (fileObj["file_id"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
                        if (!HEX_FILE_ID_REGEX.matches(fileId)) continue
                        files +=
                            WidevinePlaybackFile(
                                fileIdHex = fileId.lowercase(),
                                format = parseLenientInt(fileObj["format"] as? JsonPrimitive),
                                bitrate = parseLenientInt(fileObj["bitrate"] as? JsonPrimitive),
                                formatKey = formatKey
                            )
                    }
                }
            }
            return TrackPlaybackMediaInfo(name = name, durationMs = durationMs, mp4Files = files)
        }

        /**
         * Minimal proto3 wire decoder for `spotify.download.proto.StorageResolveResponse`:
         * - field 1 (varint): result (0 = CDN, 1 = STORAGE, 3 = RESTRICTED)
         * - field 2 (repeated string): cdnurl
         * - field 4 (bytes): fileid
         */
        fun parseStorageResolveProtobuf(data: ByteArray): StorageResolveResponse {
            var pos = 0
            var result = 0
            val cdnUrls = mutableListOf<String>()
            var fileId = ByteArray(0)

            fun readVarint(): Long {
                var shift = 0
                var value = 0L
                while (pos < data.size && shift < 64) {
                    val b = data[pos++].toInt() and 0xFF
                    value = value or ((b and 0x7F).toLong() shl shift)
                    if ((b and 0x80) == 0) return value
                    shift += 7
                }
                throw IllegalArgumentException("Truncated protobuf varint")
            }

            while (pos < data.size) {
                val tag = readVarint()
                val fieldNumber = (tag ushr 3).toInt()
                val wireType = (tag and 0x07).toInt()
                when (wireType) {
                    0 -> {
                        val v = readVarint()
                        if (fieldNumber == 1) result = v.toInt()
                    }
                    1 -> {
                        if (pos + 8 > data.size) break
                        pos += 8
                    }
                    2 -> {
                        val len = readVarint().toInt()
                        if (len < 0 || pos + len > data.size) {
                            throw IllegalArgumentException("Invalid protobuf length: $len")
                        }
                        val slice = data.copyOfRange(pos, pos + len)
                        pos += len
                        when (fieldNumber) {
                            2 -> cdnUrls += slice.toString(Charsets.UTF_8)
                            4 -> fileId = slice
                        }
                    }
                    5 -> {
                        if (pos + 4 > data.size) break
                        pos += 4
                    }
                    else -> throw IllegalArgumentException("Unsupported protobuf wire type: $wireType")
                }
            }
            return StorageResolveResponse(result = result, cdnUrls = cdnUrls, fileId = fileId)
        }

        private fun extractMediaItem(media: JsonObject, canonicalUri: String): JsonObject? {
            fun itemOf(entry: kotlinx.serialization.json.JsonElement?): JsonObject? =
                (entry as? JsonObject)?.get("item") as? JsonObject

            itemOf(media[canonicalUri])?.let { return it }
            for ((_, entry) in media) {
                itemOf(entry)?.let { return it }
            }
            return null
        }

        private fun parseLenientInt(primitive: JsonPrimitive?): Int =
            primitive?.intOrNull ?: primitive?.contentOrNull?.toIntOrNull() ?: 0

        private fun parseLenientLong(primitive: JsonPrimitive?): Long =
            primitive?.longOrNull ?: primitive?.contentOrNull?.toLongOrNull() ?: 0L
    }
}

internal object WidevineMediaUri {
    const val SCHEME = "spotfurry-wv"
    const val HOST_MANIFEST = "manifest"
    const val HOST_AUDIO = "audio"

    fun manifest(fileIdHex: String): String = "$SCHEME://$HOST_MANIFEST/$fileIdHex.m3u8"
    fun audio(fileIdHex: String): String = "$SCHEME://$HOST_AUDIO/$fileIdHex.m4a"
}

/**
 * Rewrites Spotify's sneaktables policy=1 HLS playlist for Android Media3 ExoPlayer:
 * - Points `#EXT-X-MAP` and HTTP segment lines to [audioUri] while keeping `BYTERANGE`.
 * - Sets `#EXT-X-KEY` `KEYFORMAT` to the Widevine UUID so ExoPlayer parses the PSSH data URI.
 */
internal object WidevineHlsRewriter {
    const val WIDEVINE_KEYFORMAT_UUID = "urn:uuid:edef8ba9-79d6-4ace-a3c8-27dcd51d21ed"
    private val MAP_URI_REGEX = Regex("""URI="[^"]*"""")
    private val KEYFORMAT_REGEX = Regex("""KEYFORMAT="[^"]*"""")

    fun rewriteForExoPlayer(rawM3u8: String, audioUri: String): String =
        rawM3u8
            .split('\n')
            .map { rawLine ->
                val line = rawLine.trimEnd('\r')
                when {
                    line.startsWith("#EXT-X-MAP:") ->
                        MAP_URI_REGEX.replace(line, """URI="$audioUri"""")
                    line.startsWith("#EXT-X-KEY:") ->
                        withWidevineKeyFormat(line)
                    line.startsWith("http://") || line.startsWith("https://") ->
                        audioUri
                    else -> line
                }
            }
            .joinToString("\n")

    internal fun withWidevineKeyFormat(line: String): String {
        val desired = """KEYFORMAT="$WIDEVINE_KEYFORMAT_UUID""""
        if (line.contains(desired)) return line
        return if (KEYFORMAT_REGEX.containsMatchIn(line)) {
            KEYFORMAT_REGEX.replace(line, desired)
        } else {
            "$line,$desired"
        }
    }
}

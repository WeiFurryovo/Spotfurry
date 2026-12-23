package com.weifurry.spotfurry.spotifysoloist

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.ProtocolException
import java.net.SocketTimeoutException
import java.net.URL
import java.net.UnknownHostException
import javax.net.ssl.SSLException
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

internal data class SoloistHttpReply(
    val status: Int,
    val body: ByteArray,
    val headers: Map<String, String> = emptyMap()
) {
    fun bodyUtf8(): String = body.toString(Charsets.UTF_8)
}

internal interface SoloistHttpTransport {
    fun get(url: String, headers: Map<String, String>, timeoutMs: Int = 10_000): SoloistHttpReply
    fun post(
        url: String,
        headers: Map<String, String>,
        body: ByteArray = ByteArray(0),
        timeoutMs: Int = 10_000
    ): SoloistHttpReply
}

internal class SoloistUnauthorizedException(message: String) : IllegalStateException(message)

internal class SoloistBridgeHttpException(
    val statusCode: Int,
    message: String
) : IllegalStateException(message)

internal data class SoloistRawHttpReply(
    val status: Int,
    val contentType: String,
    val body: ByteArray
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is SoloistRawHttpReply) return false
        return status == other.status &&
            contentType == other.contentType &&
            body.contentEquals(other.body)
    }

    override fun hashCode(): Int {
        var result = status
        result = 31 * result + contentType.hashCode()
        result = 31 * result + body.contentHashCode()
        return result
    }

    override fun toString(): String =
        "SoloistRawHttpReply(status=$status, contentType=$contentType, bodyBytes=${body.size})"
}

internal data class SoloistBridgeStatus(
    val soloistConnected: Boolean,
    val soloistExpired: Boolean,
    val soloistVersion: String,
    val loggedIn: Boolean,
    val isActive: Boolean,
    val deviceName: String,
    val playbackStatus: String,
    val audioQualityTier: String,
    val sourceBitDepth: Int?,
    val trackUri: String,
    val trackTitle: String,
    val trackArtist: String,
    val durationMs: Long,
    val positionMs: Long,
    val speed: Double,
    val streamGen: Int,
    val bitrateKbps: Int,
    val streamFormat: String,
    val lastError: String,
    val zcAvailable: Boolean = false,
    val zcDeviceName: String = ""
)

/**
 * Pure `HttpURLConnection` / `HttpsURLConnection` client for the private Spotfurry Soloist Bridge
 * (`server/soloist-bridge/bridge.py`). Sends the Bridge Token exclusively via `Authorization: Bearer`
 * and never logs or echoes credentials.
 */
internal class SoloistBridgeClient(
    private val configStore: SoloistConfigStore,
    private val transport: SoloistHttpTransport = DefaultSoloistHttpTransport
) {
    private val json = Json { ignoreUnknownKeys = true }

    /**
     * Verifies user-provided server URL & Bridge Token against `GET /api/status` and saves them
     * into [configStore]. Also supports pasting a one-line `spotfurry-soloist://pair?...` or JSON
     * snippet into [baseUrlRaw] when [tokenRaw] is blank.
     */
    fun verifyAndSaveConfig(baseUrlRaw: String, tokenRaw: String): SoloistBridgeStatus {
        val (baseUrl, token) = resolveInputCredentials(baseUrlRaw, tokenRaw)
        val candidate = SoloistStoredConfig(baseUrl = baseUrl, token = token)
        val status = requestStatus(config = candidate, method = "GET", path = "/api/status", body = null)
        configStore.save(
            SoloistStoredConfig(
                baseUrl = baseUrl,
                token = token,
                deviceName = status.deviceName
            )
        )
        return status
    }

    fun fetchStatus(): SoloistBridgeStatus =
        requestStatus(config = requireConfig(), method = "GET", path = "/api/status", body = null)

    fun play(uri: String, queueUris: List<String> = emptyList()): SoloistBridgeStatus {
        val trimmedUri = uri.trim()
        require(trimmedUri.isNotEmpty()) { "曲目 URI 不能为空" }
        val payload =
            PlayRequestDto(
                uri = trimmedUri,
                queueUris = queueUris.map { it.trim() }.filter { it.isNotEmpty() }
            )
        val body = json.encodeToString(payload).toByteArray(Charsets.UTF_8)
        return requestStatus(config = requireConfig(), method = "POST", path = "/api/play", body = body)
    }

    fun pause(): SoloistBridgeStatus =
        requestStatus(config = requireConfig(), method = "POST", path = "/api/pause", body = ByteArray(0))

    fun resume(): SoloistBridgeStatus =
        requestStatus(config = requireConfig(), method = "POST", path = "/api/resume", body = ByteArray(0))

    fun skipNext(): SoloistBridgeStatus =
        requestStatus(config = requireConfig(), method = "POST", path = "/api/next", body = ByteArray(0))

    fun skipPrevious(): SoloistBridgeStatus =
        requestStatus(config = requireConfig(), method = "POST", path = "/api/prev", body = ByteArray(0))

    fun seek(positionMs: Long): SoloistBridgeStatus {
        val payload = SeekRequestDto(positionMs = positionMs.coerceAtLeast(0L))
        val body = json.encodeToString(payload).toByteArray(Charsets.UTF_8)
        return requestStatus(config = requireConfig(), method = "POST", path = "/api/seek", body = body)
    }

    fun stop(): SoloistBridgeStatus =
        requestStatus(config = requireConfig(), method = "POST", path = "/api/stop", body = ByteArray(0))

    fun activate(): SoloistBridgeStatus =
        requestStatus(config = requireConfig(), method = "POST", path = "/api/activate", body = ByteArray(0))

    fun buildStreamUrl(config: SoloistStoredConfig, streamGen: Int): String =
        "${config.baseUrl.trimEnd('/')}/stream?gen=$streamGen"

    /**
     * Proxies a local LAN Spotify Connect ZeroConf HTTP request (`GET /zc?...` or `POST /zc`)
     * to the authenticated `/api/zc` bridge endpoint on the user's server.
     *
     * Preserves Soloist's exact HTTP status code (including `200` and `409`), `Content-Type`,
     * and raw response body bytes. Never logs tokens or POST body credentials.
     */
    fun proxyZeroConf(
        method: String,
        rawQuery: String,
        contentType: String?,
        body: ByteArray?
    ): SoloistRawHttpReply {
        val config = requireConfig()
        val normalizedMethod = method.trim().uppercase()
        require(normalizedMethod == "GET" || normalizedMethod == "POST") {
            "不支持的 ZeroConf 请求方法：$normalizedMethod"
        }
        val query = rawQuery.removePrefix("?")
        require(query.none { it.isWhitespace() || it.code < 0x20 || it.code == 0x7F }) {
            "ZeroConf 查询参数包含非法字符"
        }
        val url =
            if (query.isNotBlank()) {
                "${config.baseUrl.trimEnd('/')}/api/zc?$query"
            } else {
                "${config.baseUrl.trimEnd('/')}/api/zc"
            }
        val headers =
            buildMap {
                put("Authorization", "Bearer ${config.token}")
                put("Accept", "application/json, */*")
                if (normalizedMethod == "POST") {
                    val cleanContentType =
                        contentType
                            ?.replace("\r", "")
                            ?.replace("\n", "")
                            ?.trim()
                            ?.takeIf { it.isNotEmpty() }
                    if (cleanContentType != null) {
                        put("Content-Type", cleanContentType)
                    }
                }
            }
        val reply =
            executeTransport(
                method = normalizedMethod,
                url = url,
                headers = headers,
                body = if (normalizedMethod == "POST") (body ?: ByteArray(0)) else null
            )
        val replyContentType =
            reply.headers.entries
                .firstOrNull { it.key.equals("content-type", ignoreCase = true) }
                ?.value
                ?.replace("\r", "")
                ?.replace("\n", "")
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
                ?: "application/json"
        return SoloistRawHttpReply(
            status = reply.status,
            contentType = replyContentType,
            body = reply.body
        )
    }

    private fun resolveInputCredentials(baseUrlRaw: String, tokenRaw: String): Pair<String, String> {
        if (tokenRaw.isBlank()) {
            parseSoloistQuickInput(baseUrlRaw)?.let { return it }
        }
        if (baseUrlRaw.isBlank()) {
            parseSoloistQuickInput(tokenRaw)?.let { return it }
        }
        val normalizedUrl =
            normalizeSoloistBaseUrl(baseUrlRaw)
                ?: throw IllegalArgumentException(
                    "服务器地址格式无效，请使用 https:// 域名（局域网仅允许内网 IP 使用 http://）"
                )
        val cleanToken =
            sanitizeSoloistToken(tokenRaw)
                ?: throw IllegalArgumentException("Bridge Token 无效，请完整粘贴且勿包含空格或换行")
        return normalizedUrl to cleanToken
    }

    private fun requireConfig(): SoloistStoredConfig =
        configStore.load()
            ?: throw IllegalStateException("尚未配置云端 Soloist 服务器，请先扫码配对")

    private fun executeTransport(
        method: String,
        url: String,
        headers: Map<String, String>,
        body: ByteArray?
    ): SoloistHttpReply =
        try {
            if (method == "GET") {
                transport.get(url = url, headers = headers, timeoutMs = REQUEST_TIMEOUT_MS)
            } else {
                transport.post(
                    url = url,
                    headers = headers,
                    body = body ?: ByteArray(0),
                    timeoutMs = REQUEST_TIMEOUT_MS
                )
            }
        } catch (e: SocketTimeoutException) {
            throw IOException("连接云端 Soloist 服务器超时，请检查网络与服务器状态", e)
        } catch (e: UnknownHostException) {
            throw IOException("无法解析服务器域名，请检查域名 DNS 或手表网络", e)
        } catch (e: SSLException) {
            throw IOException("HTTPS 证书校验失败，请确认域名证书已签发生效", e)
        } catch (e: IOException) {
            throw IOException("无法连接云端 Soloist 服务器，请检查服务器是否已启动", e)
        }

    private fun requestStatus(
        config: SoloistStoredConfig,
        method: String,
        path: String,
        body: ByteArray?
    ): SoloistBridgeStatus {
        val url = "${config.baseUrl.trimEnd('/')}$path"
        val headers =
            buildMap {
                put("Authorization", "Bearer ${config.token}")
                put("Accept", "application/json")
                if (body != null && body.isNotEmpty()) {
                    put("Content-Type", "application/json; charset=utf-8")
                }
            }
        val reply = executeTransport(method = method, url = url, headers = headers, body = body)

        val text = reply.bodyUtf8()
        if (reply.status == 401 || reply.status == 403) {
            throw SoloistUnauthorizedException(
                "Bridge Token 校验失败（HTTP ${reply.status}），请核对服务器 .env 中的 BRIDGE_TOKEN"
            )
        }
        if (reply.status !in 200..299) {
            val serverError = extractErrorMessage(text)
            val message =
                when {
                    !serverError.isNullOrBlank() -> serverError.take(180)
                    reply.status == 503 -> "云端 Soloist 服务暂不可用（HTTP 503），请检查服务器容器与登录状态"
                    reply.status == 502 || reply.status == 504 ->
                        "反向代理或 Soloist 通信异常（HTTP ${reply.status}），请检查服务器日志"
                    reply.status in 300..399 ->
                        "服务器返回重定向（HTTP ${reply.status}），请核对最终 HTTPS 域名"
                    else -> "云端 Soloist 请求失败（HTTP ${reply.status}）"
                }
            throw SoloistBridgeHttpException(reply.status, message)
        }

        val dto =
            try {
                json.decodeFromString<BridgeStatusDto>(text)
            } catch (e: SerializationException) {
                throw IllegalStateException("服务器返回内容不是有效的 Soloist JSON，请核对域名与端口", e)
            } catch (e: IllegalArgumentException) {
                throw IllegalStateException("服务器返回内容格式异常，请核对域名与端口", e)
            }

        if (dto.ok == false) {
            throw IllegalStateException(dto.error?.takeIf { it.isNotBlank() }?.take(180) ?: "云端 Soloist 返回错误")
        }

        return SoloistBridgeStatus(
            soloistConnected = dto.soloistConnected,
            soloistExpired = dto.soloistExpired,
            soloistVersion = dto.soloistVersion.orEmpty().trim(),
            loggedIn = dto.loggedIn,
            isActive = dto.isActive,
            deviceName = dto.deviceName.orEmpty().trim(),
            playbackStatus = dto.playbackStatus.orEmpty().trim().ifEmpty { "idle" },
            audioQualityTier = dto.audioQuality?.tier.orEmpty().trim(),
            sourceBitDepth = dto.audioQuality?.sourceBitDepth,
            trackUri = dto.track?.uri.orEmpty().trim(),
            trackTitle = dto.track?.title.orEmpty().trim(),
            trackArtist = dto.track?.artist.orEmpty().trim(),
            durationMs = dto.track?.durationMs?.coerceAtLeast(0L) ?: 0L,
            positionMs = dto.positionMs.coerceAtLeast(0L),
            speed = dto.speed,
            streamGen = dto.streamGen,
            bitrateKbps = dto.bitrateKbps,
            streamFormat = dto.streamFormat.orEmpty().trim().ifEmpty { "mp3" },
            lastError = dto.lastError.orEmpty().trim(),
            zcAvailable = dto.zcAvailable,
            zcDeviceName = dto.zcDeviceName.orEmpty().trim()
        )
    }

    private fun extractErrorMessage(body: String): String? {
        if (body.isBlank()) return null
        return runCatching {
            json.decodeFromString<BridgeErrorDto>(body).error?.trim()?.takeIf { it.isNotEmpty() }
        }.getOrNull()
    }

    companion object {
        private const val REQUEST_TIMEOUT_MS = 10_000
    }
}

internal fun formatSoloistAudioQuality(status: SoloistBridgeStatus): String {
    val tierLabel =
        when (status.audioQualityTier.lowercase()) {
            "lossless" ->
                if (status.sourceBitDepth != null && status.sourceBitDepth > 0) {
                    "无损 ${status.sourceBitDepth}bit"
                } else {
                    "无损"
                }
            "very_high" -> "极高音质"
            "high" -> "高音质"
            "normal" -> "标准音质"
            "low" -> "省流"
            else -> status.audioQualityTier
        }
    val streamLabel =
        if (status.bitrateKbps > 0) {
            "${status.bitrateKbps}k ${status.streamFormat.uppercase()}"
        } else {
            status.streamFormat.uppercase()
        }
    return listOf(tierLabel, streamLabel).filter { it.isNotBlank() }.joinToString(" · ")
}

@Serializable
private data class PlayRequestDto(
    val uri: String,
    @SerialName("queue_uris") val queueUris: List<String> = emptyList()
)

@Serializable
private data class SeekRequestDto(
    @SerialName("position_ms") val positionMs: Long
)

@Serializable
private data class BridgeErrorDto(
    val ok: Boolean? = null,
    val error: String? = null
)

@Serializable
private data class BridgeAudioQualityDto(
    val tier: String? = null,
    @SerialName("source_bit_depth") val sourceBitDepth: Int? = null
)

@Serializable
private data class BridgeTrackDto(
    val uri: String? = null,
    val title: String? = null,
    val artist: String? = null,
    @SerialName("duration_ms") val durationMs: Long? = null
)

@Serializable
private data class BridgeStatusDto(
    val ok: Boolean? = null,
    val error: String? = null,
    @SerialName("soloist_connected") val soloistConnected: Boolean = false,
    @SerialName("soloist_expired") val soloistExpired: Boolean = false,
    @SerialName("soloist_version") val soloistVersion: String? = null,
    @SerialName("logged_in") val loggedIn: Boolean = false,
    @SerialName("is_active") val isActive: Boolean = false,
    @SerialName("device_name") val deviceName: String? = null,
    @SerialName("playback_status") val playbackStatus: String? = null,
    @SerialName("audio_quality") val audioQuality: BridgeAudioQualityDto? = null,
    val track: BridgeTrackDto? = null,
    @SerialName("position_ms") val positionMs: Long = 0L,
    val speed: Double = 0.0,
    @SerialName("stream_gen") val streamGen: Int = 1,
    @SerialName("bitrate_kbps") val bitrateKbps: Int = 192,
    @SerialName("stream_format") val streamFormat: String? = null,
    @SerialName("last_error") val lastError: String? = null,
    @SerialName("zc_available") val zcAvailable: Boolean = false,
    @SerialName("zc_device_name") val zcDeviceName: String? = null
)

internal object DefaultSoloistHttpTransport : SoloistHttpTransport {
    override fun get(url: String, headers: Map<String, String>, timeoutMs: Int): SoloistHttpReply =
        execute(method = "GET", url = url, headers = headers, body = null, timeoutMs = timeoutMs)

    override fun post(
        url: String,
        headers: Map<String, String>,
        body: ByteArray,
        timeoutMs: Int
    ): SoloistHttpReply =
        execute(method = "POST", url = url, headers = headers, body = body, timeoutMs = timeoutMs)

    private fun execute(
        method: String,
        url: String,
        headers: Map<String, String>,
        body: ByteArray?,
        timeoutMs: Int
    ): SoloistHttpReply {
        val connection = URL(url).openConnection() as HttpURLConnection
        try {
            connection.instanceFollowRedirects = false
            connection.useCaches = false
            connection.connectTimeout = timeoutMs
            connection.readTimeout = timeoutMs
            connection.requestMethod = method
            for ((k, v) in headers) {
                connection.setRequestProperty(k, v)
            }
            if (body != null) {
                connection.doOutput = true
                connection.setFixedLengthStreamingMode(body.size)
                connection.connect()
                if (body.isNotEmpty()) {
                    connection.outputStream.use { it.write(body) }
                }
            } else {
                connection.connect()
            }

            val status = connection.responseCode
            if (status !in 100..599) throw ProtocolException("Invalid HTTP status: $status")
            val stream = if (status in 200..299) connection.inputStream else connection.errorStream
            val bytes = stream?.readBoundedBytes() ?: ByteArray(0)
            val responseHeaders = mutableMapOf<String, String>()
            for ((key, values) in connection.headerFields) {
                if (key != null && !values.isNullOrEmpty()) {
                    responseHeaders[key.lowercase()] = values.first()
                }
            }
            return SoloistHttpReply(status = status, body = bytes, headers = responseHeaders)
        } finally {
            connection.disconnect()
        }
    }

    private fun InputStream.readBoundedBytes(maxBytes: Int = 256 * 1024): ByteArray =
        use { input ->
            val out = ByteArrayOutputStream()
            val buf = ByteArray(4096)
            var remaining = maxBytes
            while (remaining > 0) {
                val read = input.read(buf, 0, minOf(buf.size, remaining))
                if (read <= 0) break
                out.write(buf, 0, read)
                remaining -= read
            }
            out.toByteArray()
        }
}

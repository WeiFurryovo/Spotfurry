package com.weifurry.spotfurry.spotifywidevine

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.ProtocolException
import java.net.URL
import java.net.URLEncoder
import java.nio.ByteBuffer
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import javax.net.ssl.HttpsURLConnection
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

internal data class WidevineHttpReply(
    val status: Int,
    val body: ByteArray,
    val headers: Map<String, String> = emptyMap()
) {
    fun bodyUtf8(): String = body.toString(Charsets.UTF_8)
}

internal interface WidevineHttpTransport {
    fun get(url: String, headers: Map<String, String>, timeoutMs: Int = 12_000): WidevineHttpReply
    fun post(
        url: String,
        headers: Map<String, String>,
        body: ByteArray,
        timeoutMs: Int = 12_000
    ): WidevineHttpReply
}

internal class WidevineSessionExpiredException(message: String) : IllegalStateException(message)

internal class WidevineWebTokenHttpException(val statusCode: Int, message: String) :
    IllegalStateException(message)

internal data class MintedWebSession(
    val webAccessToken: String,
    val webAccessTokenExpiryMs: Long,
    val clientToken: String,
    val clientTokenExpiryMs: Long,
    val deviceId: String
)

/**
 * Replicates Spotify's web-player token minting (`sp_dc` + TOTP v61 -> `/api/token`)
 * and `client-token` acquisition (`clienttoken.spotify.com/v1/clienttoken`) needed by
 * Spotify's Widevine license & track-playback endpoints (works for both Free and Premium accounts).
 */
internal class SpotifyWebSessionClient(
    private val authStore: WidevineAuthStore,
    private val transport: WidevineHttpTransport = DefaultWidevineHttpTransport,
    private val nowMs: () -> Long = System::currentTimeMillis
) {
    private val json = Json { ignoreUnknownKeys = true }
    private val tokenLock = Any()

    /**
     * Verifies a freshly pasted `sp_dc` cookie by minting both a web access token and a
     * `client-token`, then persists the encrypted session into [authStore].
     */
    fun verifyAndSaveSession(spDcRaw: String, customUserAgentRaw: String? = null): MintedWebSession {
        val spDc = parseSpDcInput(spDcRaw)
            ?: throw IllegalArgumentException("sp_dc 格式无效，请完整复制 open.spotify.com 的 sp_dc Cookie")
        val customUa = parseUserAgentInput(customUserAgentRaw)
        val deviceId = authStore.getOrCreateDeviceId()

        val mintedWeb = mintWebAccessToken(spDc = spDc, userAgent = customUa ?: WEB_USER_AGENT)
        val mintedClient = requestClientToken(deviceId = deviceId)

        authStore.save(
            WidevineStoredAuth(
                spDc = spDc,
                deviceId = deviceId,
                customUserAgent = customUa,
                webAccessToken = mintedWeb.token,
                webAccessTokenExpiryMs = mintedWeb.expiryMs,
                clientToken = mintedClient.token,
                clientTokenExpiryMs = mintedClient.expiryMs
            )
        )
        return MintedWebSession(
            webAccessToken = mintedWeb.token,
            webAccessTokenExpiryMs = mintedWeb.expiryMs,
            clientToken = mintedClient.token,
            clientTokenExpiryMs = mintedClient.expiryMs,
            deviceId = deviceId
        )
    }

    /**
     * Returns valid cached (or freshly refreshed) Web Player `access_token` + `client-token`.
     */
    fun ensureSession(forceRefreshWebToken: Boolean = false): MintedWebSession =
        synchronized(tokenLock) {
            val stored = authStore.load()
                ?: throw WidevineSessionExpiredException("尚未导入 open.spotify.com 的 sp_dc 登录凭证")
            val now = nowMs()
            val ua = stored.customUserAgent ?: WEB_USER_AGENT

            val (webToken, webExpiry) =
                if (!forceRefreshWebToken &&
                    stored.webAccessToken.isNotBlank() &&
                    stored.webAccessTokenExpiryMs > now + TOKEN_REFRESH_LEAD_MS
                ) {
                    stored.webAccessToken to stored.webAccessTokenExpiryMs
                } else {
                    val minted = mintWebAccessToken(stored.spDc, ua)
                    minted.token to minted.expiryMs
                }

            val (clientTok, clientExpiry) =
                if (stored.clientToken.isNotBlank() &&
                    stored.clientTokenExpiryMs > now + TOKEN_REFRESH_LEAD_MS
                ) {
                    stored.clientToken to stored.clientTokenExpiryMs
                } else {
                    val minted = requestClientToken(stored.deviceId)
                    minted.token to minted.expiryMs
                }

            if (webToken != stored.webAccessToken ||
                webExpiry != stored.webAccessTokenExpiryMs ||
                clientTok != stored.clientToken ||
                clientExpiry != stored.clientTokenExpiryMs
            ) {
                authStore.save(
                    stored.copy(
                        webAccessToken = webToken,
                        webAccessTokenExpiryMs = webExpiry,
                        clientToken = clientTok,
                        clientTokenExpiryMs = clientExpiry
                    )
                )
            }

            MintedWebSession(
                webAccessToken = webToken,
                webAccessTokenExpiryMs = webExpiry,
                clientToken = clientTok,
                clientTokenExpiryMs = clientExpiry,
                deviceId = stored.deviceId
            )
        }

    fun spClientHeaders(session: MintedWebSession): Map<String, String> =
        mapOf(
            "Authorization" to "Bearer ${session.webAccessToken}",
            "client-token" to session.clientToken,
            "User-Agent" to WEB_USER_AGENT,
            "app-platform" to WEB_PLATFORM,
            "spotify-app-version" to WEB_CLIENT_VERSION,
            "origin" to "https://open.spotify.com",
            "referer" to "https://open.spotify.com/"
        )

    private fun mintWebAccessToken(spDc: String, userAgent: String): TokenGrant {
        val currentMs = nowMs()
        var totpNow = generateWebPlayerTotpV61(currentMs)
        var totpServer = "unavailable"
        var offsetMs = 0L

        runCatching {
            val st =
                transport.get(
                    url = SERVER_TIME_URL,
                    headers = mapOf("User-Agent" to userAgent),
                    timeoutMs = 4_000
                )
            val parsedServerMs =
                runCatching {
                    json.decodeFromString<ServerTimeResponse>(st.bodyUtf8())
                        .serverTime
                        ?.takeIf { it > 0L }
                        ?.times(1_000L)
                }.getOrNull() ?: parseHttpDateMs(st.headers["date"])

            if (parsedServerMs != null) {
                totpServer = generateWebPlayerTotpV61(parsedServerMs)
                offsetMs = computeClockOffsetMs(parsedServerMs, currentMs)
                if (offsetMs != 0L) {
                    totpNow = totpServer
                }
            }
        }

        val tokenUrl =
            buildString {
                append(WEB_TOKEN_URL)
                append("?reason=transport")
                append("&productType=web-player")
                append("&totp=").append(URLEncoder.encode(totpNow, "UTF-8"))
                append("&totpVer=").append(TOTP_VERSION)
                append("&totpServer=").append(URLEncoder.encode(totpServer, "UTF-8"))
            }

        val reply =
            transport.get(
                url = tokenUrl,
                headers =
                    mapOf(
                        "Cookie" to "sp_dc=$spDc",
                        "User-Agent" to userAgent,
                        "Accept" to "application/json"
                    ),
                timeoutMs = 10_000
            )

        if (reply.status == 401 || reply.status == 403) {
            throw WidevineSessionExpiredException("sp_dc 已失效或被 Spotify 拒绝（HTTP ${reply.status}），请重新导入")
        }
        if (reply.status != 200) {
            throw WidevineWebTokenHttpException(
                reply.status,
                "获取 Spotify 网页令牌失败（HTTP ${reply.status}）"
            )
        }

        val parsed = json.decodeFromString<WebAccessTokenResponse>(reply.bodyUtf8())
        val token = parsed.accessToken.trim()
        if (token.isEmpty()) {
            throw IllegalStateException("Spotify 未返回有效的网页访问令牌")
        }
        val expiryMs =
            parsed.expirationTimestampMs
                ?.let { it - offsetMs }
                ?: (currentMs + 3_600_000L)
        return TokenGrant(token = token, expiryMs = expiryMs)
    }

    private fun requestClientToken(deviceId: String): TokenGrant {
        val payload =
            ClientTokenRequest(
                clientData =
                    ClientTokenClientData(
                        clientVersion = WEB_CLIENT_VERSION,
                        clientId = WEB_CLIENT_ID,
                        jsSdkData =
                            JsSdkData(
                                deviceBrand = "unknown",
                                deviceModel = "unknown",
                                os = "android",
                                osVersion = "14",
                                deviceId = deviceId,
                                deviceType = "smartphone"
                            )
                    )
            )
        val bodyBytes = json.encodeToString(payload).toByteArray(Charsets.UTF_8)
        val reply =
            transport.post(
                url = CLIENT_TOKEN_URL,
                headers =
                    mapOf(
                        "Accept" to "application/json",
                        "Content-Type" to "application/json",
                        "User-Agent" to WEB_USER_AGENT
                    ),
                body = bodyBytes,
                timeoutMs = 10_000
            )
        if (reply.status != 200) {
            throw IllegalStateException("获取 Spotify client-token 失败（HTTP ${reply.status}）")
        }
        val parsed = json.decodeFromString<ClientTokenResponse>(reply.bodyUtf8())
        val token = parsed.grantedToken?.token?.trim().orEmpty()
        if (token.isEmpty()) {
            throw IllegalStateException("Spotify 未返回有效的 client-token")
        }
        val refreshSeconds = parsed.grantedToken?.refreshAfterSeconds ?: 1_209_600L
        val expiresSeconds = parsed.grantedToken?.expiresAfterSeconds ?: refreshSeconds
        val expiryMs = nowMs() + expiresSeconds.coerceAtLeast(300L) * 1_000L
        return TokenGrant(token = token, expiryMs = expiryMs)
    }

    companion object {
        const val TOTP_VERSION = 61
        const val WEB_CLIENT_ID = "d8a5ed958d274c2e8ee717e6a4b0971d"
        const val WEB_CLIENT_VERSION = "1.3.8.509.g26b6eac7300d"
        const val WEB_PLATFORM = "WebPlayer"
        const val WEB_USER_AGENT =
            "Mozilla/5.0 (Linux; Android 14; Mobile) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"

        const val WEB_TOKEN_URL = "https://open.spotify.com/api/token"
        const val SERVER_TIME_URL = "https://open.spotify.com/api/server-time"
        const val CLIENT_TOKEN_URL = "https://clienttoken.spotify.com/v1/clienttoken"

        private const val CLOCK_SKEW_THRESHOLD_MS = 120_000L
        private const val TOKEN_REFRESH_LEAD_MS = 60_000L
        private const val OBFUSCATED_SECRET_V61 = ",7/*F(\"rLJ2oxaKL^f+E1xvP@N"

        /**
         * Generates Spotify Web Player 6-digit TOTP (v61, HMAC-SHA1, 30 s step).
         */
        fun generateWebPlayerTotpV61(timestampMs: Long): String {
            val secretBuilder = StringBuilder()
            for (i in OBFUSCATED_SECRET_V61.indices) {
                secretBuilder.append(OBFUSCATED_SECRET_V61[i].code xor ((i % 33) + 9))
            }
            val keyBytes = secretBuilder.toString().toByteArray(Charsets.UTF_8)
            val counter = timestampMs / 1_000L / 30L
            val msg = ByteBuffer.allocate(8).putLong(counter).array()
            val mac = Mac.getInstance("HmacSHA1")
            mac.init(SecretKeySpec(keyBytes, "HmacSHA1"))
            val digest = mac.doFinal(msg)
            val offset = digest[digest.size - 1].toInt() and 0x0F
            val binary =
                ((digest[offset].toInt() and 0x7F) shl 24) or
                    ((digest[offset + 1].toInt() and 0xFF) shl 16) or
                    ((digest[offset + 2].toInt() and 0xFF) shl 8) or
                    (digest[offset + 3].toInt() and 0xFF)
            return (binary % 1_000_000).toString().padStart(6, '0')
        }

        fun computeClockOffsetMs(serverMs: Long, localMs: Long): Long {
            val diff = serverMs - localMs
            return if (kotlin.math.abs(diff) > CLOCK_SKEW_THRESHOLD_MS) diff else 0L
        }

        fun parseHttpDateMs(dateHeader: String?): Long? {
            if (dateHeader.isNullOrBlank()) return null
            return runCatching {
                ZonedDateTime.parse(dateHeader.trim(), DateTimeFormatter.RFC_1123_DATE_TIME)
                    .toInstant()
                    .toEpochMilli()
            }.getOrNull()
        }
    }
}

private data class TokenGrant(val token: String, val expiryMs: Long)

@Serializable
private data class ServerTimeResponse(
    val serverTime: Long? = null
)

@Serializable
private data class WebAccessTokenResponse(
    val accessToken: String = "",
    @SerialName("accessTokenExpirationTimestampMs")
    val expirationTimestampMs: Long? = null
)

@Serializable
private data class ClientTokenRequest(
    @SerialName("client_data") val clientData: ClientTokenClientData
)

@Serializable
private data class ClientTokenClientData(
    @SerialName("client_version") val clientVersion: String,
    @SerialName("client_id") val clientId: String,
    @SerialName("js_sdk_data") val jsSdkData: JsSdkData
)

@Serializable
private data class JsSdkData(
    @SerialName("device_brand") val deviceBrand: String,
    @SerialName("device_model") val deviceModel: String,
    val os: String,
    @SerialName("os_version") val osVersion: String,
    @SerialName("device_id") val deviceId: String,
    @SerialName("device_type") val deviceType: String
)

@Serializable
private data class ClientTokenResponse(
    @SerialName("granted_token") val grantedToken: GrantedTokenDto? = null
)

@Serializable
private data class GrantedTokenDto(
    val token: String? = null,
    @SerialName("expires_after_seconds") val expiresAfterSeconds: Long? = null,
    @SerialName("refresh_after_seconds") val refreshAfterSeconds: Long? = null
)

internal object DefaultWidevineHttpTransport : WidevineHttpTransport {
    override fun get(url: String, headers: Map<String, String>, timeoutMs: Int): WidevineHttpReply =
        execute(method = "GET", url = url, headers = headers, body = null, timeoutMs = timeoutMs)

    override fun post(
        url: String,
        headers: Map<String, String>,
        body: ByteArray,
        timeoutMs: Int
    ): WidevineHttpReply =
        execute(method = "POST", url = url, headers = headers, body = body, timeoutMs = timeoutMs)

    private fun execute(
        method: String,
        url: String,
        headers: Map<String, String>,
        body: ByteArray?,
        timeoutMs: Int
    ): WidevineHttpReply {
        val connection = URL(url).openConnection() as HttpsURLConnection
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
            return WidevineHttpReply(status = status, body = bytes, headers = responseHeaders)
        } finally {
            connection.disconnect()
        }
    }

    private fun InputStream.readBoundedBytes(maxBytes: Int = 512 * 1024): ByteArray =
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

package com.weifurry.spotfurry.spotifynative

import java.io.IOException
import java.io.InputStream
import java.net.ProtocolException
import java.net.URL
import java.net.URLEncoder
import javax.net.ssl.HttpsURLConnection
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

internal data class SpotifyDeviceAuthSession(
    val deviceCode: String,
    val userCode: String,
    val verificationUri: String,
    val verificationUriComplete: String,
    val expiresAtMs: Long,
    val intervalSeconds: Int
)

internal sealed interface DevicePollOutcome {
    data class Authorized(val accessToken: String) : DevicePollOutcome
    data object Pending : DevicePollOutcome
    data object SlowDown : DevicePollOutcome
    data object Denied : DevicePollOutcome
    data object Expired : DevicePollOutcome
    data class Failed(val message: String) : DevicePollOutcome
}

internal data class DeviceHttpReply(val status: Int, val body: String)

/**
 * RFC 8628 Spotify Device Authorization Grant client for standalone Wear OS login
 * without a watch WebView, redirect server, or third-party backend.
 *
 * Uses Spotify's first-party Keymaster client ID solely against accounts.spotify.com
 * (never api.spotify.com, where the shared Keymaster client ID is globally rate-limited 429).
 */
internal class SpotifyDeviceAuthClient(
    private val post: (url: String, form: ByteArray) -> DeviceHttpReply = ::postSpotifyForm,
    private val nowMs: () -> Long = System::currentTimeMillis,
    private val dispatcher: CoroutineDispatcher = Dispatchers.IO
) {
    private val json = Json { ignoreUnknownKeys = true }

    suspend fun startAuthorization(): Result<SpotifyDeviceAuthSession> =
        withContext(dispatcher) {
            runCatching {
                val form =
                    encodeForm(
                        "client_id" to KEYMASTER_CLIENT_ID,
                        "scope" to DEVICE_STREAMING_SCOPES,
                        "intent" to "login"
                    )
                val reply = try {
                    post(DEVICE_AUTHORIZE_URL, form)
                } finally {
                    form.fill(0)
                }

                if (reply.status != 200) {
                    val code = parseOAuthErrorCode(reply.body)
                    throw IllegalStateException(
                        when {
                            reply.status == 429 -> "Spotify 请求过于频繁，请稍后再试"
                            code == "invalid_scope" -> "设备登录权限被 Spotify 拒绝"
                            code == "unauthorized_client" -> "Spotify 暂不支持当前设备码登录"
                            else -> "无法创建配对码（HTTP ${reply.status}）"
                        }
                    )
                }

                val parsed = json.decodeFromString<DeviceAuthorizeResponse>(reply.body)
                val deviceCode = parsed.deviceCode.trim()
                val userCode = parsed.userCode.trim()
                val verificationUri = parsed.verificationUri.trim().ifBlank { DEFAULT_PAIR_URL }
                val completeUri =
                    parsed.verificationUriComplete
                        ?.trim()
                        ?.takeIf { it.startsWith("https://") }
                        ?: "$verificationUri?code=${URLEncoder.encode(userCode, "UTF-8")}"

                require(deviceCode.isNotEmpty() && userCode.isNotEmpty()) {
                    "Spotify 返回的设备码无效"
                }
                require(verificationUri.startsWith("https://")) {
                    "配对链接不是 HTTPS"
                }

                val expiresIn = parsed.expiresIn.coerceIn(60, 7_200)
                val interval = parsed.interval.coerceIn(5, 30)
                SpotifyDeviceAuthSession(
                    deviceCode = deviceCode,
                    userCode = userCode,
                    verificationUri = verificationUri,
                    verificationUriComplete = completeUri,
                    expiresAtMs = nowMs() + expiresIn * 1_000L,
                    intervalSeconds = interval
                )
            }.onFailure { if (it is CancellationException) throw it }
        }

    suspend fun pollToken(deviceCode: String): DevicePollOutcome =
        withContext(dispatcher) {
            if (deviceCode.isBlank()) {
                return@withContext DevicePollOutcome.Failed("配对会话无效，请刷新重试")
            }
            val form =
                encodeForm(
                    "client_id" to KEYMASTER_CLIENT_ID,
                    "grant_type" to DEVICE_GRANT_TYPE,
                    "device_code" to deviceCode
                )
            try {
                val reply = try {
                    post(TOKEN_URL, form)
                } finally {
                    form.fill(0)
                }

                when (reply.status) {
                    200 -> {
                        val tokenResp = json.decodeFromString<DeviceTokenResponse>(reply.body)
                        val token = tokenResp.accessToken.trim()
                        if (token.isNotEmpty() && tokenResp.tokenType.equals("Bearer", ignoreCase = true)) {
                            DevicePollOutcome.Authorized(token)
                        } else {
                            DevicePollOutcome.Failed("Spotify 返回的令牌无效")
                        }
                    }
                    400 -> {
                        when (parseOAuthErrorCode(reply.body)) {
                            "authorization_pending" -> DevicePollOutcome.Pending
                            "slow_down" -> DevicePollOutcome.SlowDown
                            "access_denied" -> DevicePollOutcome.Denied
                            "expired_token" -> DevicePollOutcome.Expired
                            else -> DevicePollOutcome.Failed("配对码已失效，请重新生成")
                        }
                    }
                    429 -> DevicePollOutcome.SlowDown
                    else -> DevicePollOutcome.Failed("等待授权失败（HTTP ${reply.status}）")
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: IOException) {
                DevicePollOutcome.Failed("网络连接 Spotify 失败，请检查手表网络")
            } catch (_: Exception) {
                DevicePollOutcome.Failed("解析 Spotify 授权响应失败")
            }
        }

    private fun parseOAuthErrorCode(body: String): String? =
        try {
            json.decodeFromString<DeviceOAuthError>(body).error?.trim()?.lowercase()
        } catch (_: Exception) {
            null
        }

    companion object {
        const val KEYMASTER_CLIENT_ID = "65b708073fc0480ea92a077233ca87bd"
        const val DEVICE_STREAMING_SCOPES = "streaming"
        const val DEVICE_AUTHORIZE_URL = "https://accounts.spotify.com/oauth2/device/authorize"
        const val TOKEN_URL = "https://accounts.spotify.com/api/token"
        const val DEVICE_GRANT_TYPE = "urn:ietf:params:oauth:grant-type:device_code"
        const val DEFAULT_PAIR_URL = "https://spotify.com/pair"
    }
}

@Serializable
private data class DeviceAuthorizeResponse(
    @SerialName("device_code") val deviceCode: String = "",
    @SerialName("user_code") val userCode: String = "",
    @SerialName("verification_uri") val verificationUri: String = "",
    @SerialName("verification_uri_complete") val verificationUriComplete: String? = null,
    @SerialName("expires_in") val expiresIn: Int = 600,
    val interval: Int = 5
)

@Serializable
private data class DeviceTokenResponse(
    @SerialName("access_token") val accessToken: String = "",
    @SerialName("token_type") val tokenType: String = ""
)

@Serializable
private data class DeviceOAuthError(
    val error: String? = null
)

private fun encodeForm(vararg fields: Pair<String, String>): ByteArray =
    fields
        .joinToString("&") { (key, value) ->
            "$key=${URLEncoder.encode(value, "UTF-8")}"
        }
        .toByteArray(Charsets.UTF_8)

private fun postSpotifyForm(url: String, form: ByteArray): DeviceHttpReply {
    val connection = (URL(url).openConnection() as HttpsURLConnection)
    try {
        connection.instanceFollowRedirects = false
        connection.useCaches = false
        connection.connectTimeout = 15_000
        connection.readTimeout = 15_000
        connection.requestMethod = "POST"
        connection.doOutput = true
        connection.setFixedLengthStreamingMode(form.size)
        connection.setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
        connection.setRequestProperty("Accept", "application/json")
        connection.connect()
        connection.outputStream.use { it.write(form) }

        val status = connection.responseCode
        if (status !in 100..599) throw ProtocolException("Invalid HTTP status")
        val stream = if (status in 200..299) connection.inputStream else connection.errorStream
        val body = stream?.readBoundedUtf8() ?: ""
        return DeviceHttpReply(status, body)
    } finally {
        connection.disconnect()
    }
}

private fun InputStream.readBoundedUtf8(maxBytes: Int = 32_768): String =
    use { input ->
        val out = java.io.ByteArrayOutputStream()
        val buf = ByteArray(2048)
        var remaining = maxBytes
        while (remaining > 0) {
            val read = input.read(buf, 0, minOf(buf.size, remaining))
            if (read <= 0) break
            out.write(buf, 0, read)
            remaining -= read
        }
        out.toString(Charsets.UTF_8.name())
    }

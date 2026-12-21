package com.weifurry.spotfurry.data.spotify

import com.weifurry.spotfurry.data.auth.PairingFormatError
import com.weifurry.spotfurry.data.auth.PairingHttpClient
import com.weifurry.spotfurry.data.auth.PairingHttpError
import java.io.IOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketTimeoutException
import java.net.URI
import java.net.UnknownHostException
import javax.net.ssl.SSLException
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString

internal class SpotifyPairingClient(
    private val httpClient: PairingHttpClient = PairingHttpClient()
) {
    suspend fun startPairing(authBaseUrl: String): Result<SpotifyPairingStartResponse> =
        runCatching {
            require(authBaseUrl.isNotBlank()) { "缺少 Spotify 授权后端地址" }
            httpClient.requestJson(
                url = httpClient.endpoint(authBaseUrl, "/api/spotify/pairing/start"),
                method = "POST"
            ) {
                decodeFromString<SpotifyPairingStartResponse>(it)
            }
        }.mapFailure("无法创建 Spotify 扫码登录会话")

    suspend fun checkStatus(
        authBaseUrl: String,
        sessionId: String,
        watchSecret: String
    ): Result<SpotifyPairingStatusResponse> =
        runCatching {
            require(authBaseUrl.isNotBlank()) { "缺少 Spotify 授权后端地址" }
            require(sessionId.isNotBlank()) { "缺少 Spotify sessionId" }
            require(watchSecret.isNotBlank()) { "缺少 Spotify watchSecret" }

            httpClient.requestJson(
                url =
                    httpClient.endpoint(
                        authBaseUrl,
                        "/api/spotify/pairing/status?sessionId=${httpClient.urlEncode(sessionId)}"
                    ),
                method = "GET",
                bearerToken = watchSecret
            ) {
                decodeFromString<SpotifyPairingStatusResponse>(it)
            }
        }.mapFailure("无法读取 Spotify 扫码登录状态")

    private fun <T> Result<T>.mapFailure(prefix: String): Result<T> =
        fold(
            onSuccess = { Result.success(it) },
            onFailure = {
                if (it is CancellationException) throw it
                Result.failure(IllegalStateException(prefix, it))
            }
        )
}

// Only return short, fixed text and numeric status codes. Never expose a pairing URL,
// a watch secret or an OAuth response to the UI, screenshots or the logs.
internal fun Throwable.pairingHint(): String {
    val chain = generateSequence(this) { it.cause }.take(6).toList()
    val http = chain.filterIsInstance<PairingHttpError>().firstOrNull()
    return when {
        http?.cloudflareCode != null -> "CF ${http.cloudflareCode} · HTTP ${http.status}\n配对请求被拒绝"
        http?.status == 429 -> "HTTP 429 · 请求过多\n稍后再试"
        http?.status == 403 -> "HTTP 403 · 拒绝访问"
        http?.status == 404 -> "HTTP 404 · 接口未找到"
        http != null && http.status in 300..399 -> "HTTP ${http.status} · 意外跳转\n请检查网络登录"
        http != null -> "HTTP ${http.status} · 配对服务异常"
        chain.any { it is UnknownHostException } -> "DNS · 无法解析域名\n请检查手表网络"
        chain.any { it is SocketTimeoutException } -> "TIMEOUT · 连接超时\n请检查网络再试"
        chain.any { it is SSLException } -> "TLS · 安全连接失败\n请核对手表时间"
        chain.any { it is ConnectException || it is NoRouteToHostException } -> "CONNECT · 无法连接服务"
        chain.any { it is PairingFormatError } -> "FORMAT · 返回格式异常"
        chain.any { it is IOException } -> "IO · 网络读写失败"
        else -> "CLIENT · 客户端错误"
    }
}

// The start POST allocates a session; never replay it automatically. Only retry
// transient failures while reading the status of the same, still-valid session.
internal fun Throwable.canRetryStatus(): Boolean {
    val chain = generateSequence(this) { it.cause }.take(6).toList()
    if (chain.any { it is CancellationException || it is SSLException || it is PairingFormatError }) return false
    val http = chain.filterIsInstance<PairingHttpError>().firstOrNull()
    if (http != null) return http.cloudflareCode == null && http.status in setOf(502, 503, 504)
    return chain.any { it is IOException }
}

internal fun SpotifyPairingStartResponse.validationHint(): String? {
    if (sessionId.isBlank() || watchSecret.isBlank() || code.isBlank()) return "SESSION · 配对信息不全"
    if (pairUrl.toByteArray().size > 1500) return "URL · 配对地址过长"
    val address = runCatching { URI(pairUrl) }.getOrNull()
    if (address == null || !address.scheme.equals("https", ignoreCase = true) ||
        address.host.isNullOrBlank() || address.rawUserInfo != null
    ) return "URL · 配对地址无效"
    if (expiresAt <= 0 || pollAfterMs <= 0) return "FORMAT · 时间参数异常"
    return null
}

@Serializable
internal data class SpotifyPairingStartResponse(
    val sessionId: String,
    val watchSecret: String,
    val code: String,
    val pairUrl: String,
    val expiresAt: Long,
    val pollAfterMs: Int
)

@Serializable
internal data class SpotifyPairingStatusResponse(
    val status: String,
    val expiresAt: Long? = null,
    val accessToken: String? = null,
    val expiresIn: Int? = null,
    val tokenType: String? = null,
    val scope: String? = null,
    val error: String? = null
)

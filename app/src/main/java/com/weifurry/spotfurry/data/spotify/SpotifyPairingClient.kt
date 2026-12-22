package com.weifurry.spotfurry.data.spotify

import com.weifurry.spotfurry.data.auth.PairingFormatError
import com.weifurry.spotfurry.data.auth.PairingHttpClient
import com.weifurry.spotfurry.data.auth.PairingHttpError
import com.weifurry.spotfurry.data.auth.PairingIoError
import java.io.EOFException
import java.io.IOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.ProtocolException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.URI
import java.net.UnknownHostException
import javax.net.ssl.SSLException
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.Json

// Only compare clocks when the two local samples bracket a short HTTPS request.
// HTTP Date has second precision. Ignore unreliable samples instead of changing
// the device clock, rewriting token lifetimes, or trusting a server-supplied offset.
internal enum class PairingClock { FAST, SLOW }

internal fun pairingClockSkew(startMs: Long, endMs: Long, serverMs: Long): PairingClock? {
    if (startMs <= 0L || endMs < startMs || serverMs <= 0L) return null
    val elapsed = endMs - startMs
    if (elapsed > 15_000L) return null
    val delta = startMs + elapsed / 2 - serverMs
    return when {
        delta >= 120_000L -> PairingClock.FAST
        delta <= -120_000L -> PairingClock.SLOW
        else -> null
    }
}

internal class PairingClockError(val direction: PairingClock) : IllegalStateException("CLOCK")

internal class SpotifyPairingClient(
    private val httpClient: PairingHttpClient = PairingHttpClient(),
    private val nowMs: () -> Long = System::currentTimeMillis
) {
    suspend fun startPairing(authBaseUrl: String, challenge: String? = null): Result<SpotifyPairingStartResponse> =
        runCatching {
            require(isValidPairingBackend(authBaseUrl)) { "无效的配对服务地址" }
            val started = nowMs()
            httpClient.requestJson(
                url = httpClient.endpoint(authBaseUrl, "/api/spotify/pairing/start"),
                method = "POST",
                pkceChallenge = challenge,
                onServerDate = { serverMs ->
                    pairingClockSkew(started, nowMs(), serverMs)?.let { throw PairingClockError(it) }
                }
            ) {
                decodeFromString<SpotifyPairingStartResponse>(it)
            }
        }.mapFailure("无法创建 Spotify 扫码登录会话")

    // A single optional, unauthenticated GET on the same backend. Never replay a
    // start POST to diagnose an ambiguous result, and never send the watch secret.
    suspend fun checkHealth(authBaseUrl: String): String {
        if (!isValidPairingBackend(authBaseUrl)) return "CONFIG"
        return try {
            httpClient.requestJson(
                url = httpClient.endpoint(authBaseUrl, "/api/health"),
                method = "GET",
                timeoutMs = 4_000
            ) { healthCode(it) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            e.diagnosticCode()
        }
    }

    suspend fun checkStatus(
        authBaseUrl: String,
        sessionId: String,
        watchSecret: String
    ): Result<SpotifyPairingStatusResponse> =
        runCatching {
            require(isValidPairingBackend(authBaseUrl)) { "无效的配对服务地址" }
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

@Serializable
private data class PairingHealth(
    val ok: Boolean,
    val spotifyOAuthConfigured: Boolean? = null,
    val spotifyWatchPkceConfigured: Boolean? = null,
    val spotifyWatchScopesConfigured: Boolean? = null
)

internal fun Json.healthCode(body: String): String {
    val health = decodeFromString<PairingHealth>(body)
    // A PKCE-only backend does not require a client secret. Older servers
    // advertise only their legacy OAuth configuration.
    return when {
        !health.ok -> "NOT-READY"
        (health.spotifyWatchPkceConfigured ?: health.spotifyOAuthConfigured) == false -> "NO-OAUTH"
        health.spotifyWatchScopesConfigured == false -> "SCOPES"
        else -> "OK"
    }
}

internal fun Throwable.needsHealthCheck(): Boolean {
    val causes = generateSequence(this) { it.cause }.take(8).toList()
    return causes.any { it is IOException } &&
        causes.none { it is PairingHttpError || it is CancellationException }
}

// Matching well-known socket errors is best-effort. Only fixed identifiers leave
// this function. Never show the original error message, host or query parameters.
internal fun Throwable.diagnosticCode(): String {
    val chain = generateSequence(this) { it.cause }.take(8).toList()
    val http = chain.filterIsInstance<PairingHttpError>().firstOrNull()
    if (http != null) return http.cloudflareCode?.let { "CF$it" } ?: "HTTP${http.status}"
    fun mentions(text: String) = chain.any { it is IOException && it.message?.contains(text, ignoreCase = true) == true }
    val code = when {
        chain.any { it is PairingFormatError } -> "FORMAT"
        chain.any { it is UnknownHostException } -> "DNS"
        chain.any { it is SocketTimeoutException } -> "TIMEOUT"
        chain.any { it is java.security.cert.CertificateException || it is javax.net.ssl.SSLPeerUnverifiedException } -> "CERT"
        mentions("ECONNRESET") || mentions("connection reset") -> "RESET"
        mentions("ECONNREFUSED") || mentions("connection refused") -> "REFUSED"
        mentions("EPIPE") || mentions("broken pipe") -> "PIPE"
        mentions("ENETUNREACH") || mentions("EHOSTUNREACH") || chain.any { it is NoRouteToHostException } -> "NO-ROUTE"
        mentions("unexpected end of stream") || chain.any { it is EOFException } -> "EOF"
        chain.any { it is SSLException } -> "TLS"
        chain.any { it is ConnectException } -> "CONNECT"
        chain.any { it is ProtocolException } -> "PROTOCOL"
        chain.any { it is SocketException } -> "SOCKET"
        chain.any { it is IOException } -> "IO"
        else -> "CLIENT"
    }
    val step = chain.filterIsInstance<PairingIoError>().firstOrNull()?.step
    return if (step == null) code else "${step.name}-$code"
}

// Only return short, fixed text and numeric status codes. Never expose a pairing URL,
// a watch secret or an OAuth response to the UI, screenshots or the logs.
internal fun Throwable.pairingHint(): String {
    val chain = generateSequence(this) { it.cause }.take(8).toList()
    chain.filterIsInstance<PairingClockError>().firstOrNull()?.let {
        val direction = if (it.direction == PairingClock.FAST) "快" else "慢"
        return "CLOCK · 手表时间偏$direction\n请开启自动日期和时间，同步后刷新"
    }
    val http = chain.filterIsInstance<PairingHttpError>().firstOrNull()
    if (http == null && chain.any { it is PairingIoError }) {
        val code = diagnosticCode()
        val explanation = when (code.substringAfter('-')) {
            "DNS" -> "域名解析失败"
            "TIMEOUT" -> "网络超时"
            "RESET" -> "连接被重置"
            "REFUSED" -> "连接被拒绝"
            "PIPE", "EOF" -> "连接提前中断"
            "TLS", "CERT" -> "安全连接失败，请核对手表时间"
            "NO-ROUTE" -> "网络不可达"
            "PROTOCOL" -> "响应协议异常"
            else -> "网络通信失败"
        }
        return "$code · $explanation"
    }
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
    if (chain.any { it is CancellationException || it is SSLException || it is ProtocolException || it is PairingFormatError }) return false
    val http = chain.filterIsInstance<PairingHttpError>().firstOrNull()
    if (http != null) return http.cloudflareCode == null && http.status in setOf(502, 503, 504)
    return chain.any { it is IOException }
}

private val pairingCode = Regex("[A-Za-z0-9-]{1,16}")

internal fun isValidPairingBackend(value: String): Boolean {
    val address = runCatching { URI(value) }.getOrNull() ?: return false
    return address.scheme.equals("https", ignoreCase = true) && !address.host.isNullOrBlank() &&
        address.rawUserInfo == null && address.rawQuery == null && address.rawFragment == null &&
        (address.port == -1 || address.port in 1..65535)
}

internal fun SpotifyPairingStartResponse.validationHint(): String? {
    if (sessionId.isBlank() || watchSecret.isBlank() || !pairingCode.matches(code)) return "SESSION · 配对信息不全"
    if (pairUrl.toByteArray().size > 1500) return "URL · 配对地址过长"
    val address = runCatching { URI(pairUrl) }.getOrNull()
    if (address == null || !address.scheme.equals("https", ignoreCase = true) ||
        address.host.isNullOrBlank() || address.rawUserInfo != null ||
        (address.port != -1 && address.port !in 1..65535)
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
    val pollAfterMs: Int,
    val pkce: Boolean = false
) {
    override fun toString() = "SpotifyPairingStartResponse(redacted)"
}

@Serializable
internal data class SpotifyPairingStatusResponse(
    val status: String,
    val expiresAt: Long? = null,
    val authorizationCode: String? = null,
    val clientId: String? = null,
    val redirectUri: String? = null,
    val accessToken: String? = null,
    val expiresIn: Int? = null,
    val tokenType: String? = null,
    val scope: String? = null,
    val error: String? = null
) {
    override fun toString() = "SpotifyPairingStatusResponse(redacted)"
}


internal suspend fun SpotifySession.acceptPairing(
    reply: SpotifyPairingStatusResponse,
    usePkce: Boolean,
    verifier: String,
    allowLegacy: Boolean
): Result<Unit> {
    fun invalid() = Result.failure<Unit>(SpotifySessionException("OAUTH"))
    if (reply.status != "authorized" || !reply.error.isNullOrBlank()) return invalid()
    if (usePkce) {
        val code = reply.authorizationCode ?: return invalid()
        val id = reply.clientId ?: return invalid()
        val redirect = reply.redirectUri ?: return invalid()
        if (reply.accessToken != null || !code.isToken() || !id.isToken() || !isValidPairingBackend(redirect)) return invalid()
        return acceptCode(code, id, redirect, verifier)
    }
    if (!allowLegacy || !canStartShortLogin() || reply.authorizationCode != null || reply.clientId != null ||
        reply.redirectUri != null || reply.tokenType?.equals("Bearer", ignoreCase = true) == false
    ) return invalid()
    val seconds = reply.expiresIn ?: 3600
    if (seconds <= 60) return invalid()
    return acceptLegacy(reply.accessToken ?: return invalid(), seconds, reply.scope, protectRenewable = true)
}

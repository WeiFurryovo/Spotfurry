package com.weifurry.spotfurry.spotifywidevine

import java.io.IOException
import java.net.URI
import java.net.URLEncoder

internal class WidevineLicenseHttpException(
    val statusCode: Int,
    val retryAfterMs: Long? = null,
    message: String = "Widevine 授权失败（HTTP $statusCode）"
) : IOException(message) {
    val isThrottled: Boolean get() = statusCode == 429
}

/**
 * Multi-endpoint Spotify Widevine audio license & allowlisted Google CDM provisioning client.
 * Matches Flutify's host rotation, `lastGoodHost` pinning, and HTTP 429 throttle discipline.
 */
internal class SpotifyWidevineLicenseClient(
    private val sessionClient: SpotifyWebSessionClient,
    private val transport: WidevineHttpTransport = DefaultWidevineHttpTransport,
    private val hosts: List<String> = DEFAULT_HOSTS,
    private val timeoutMs: Int = 12_000,
    private val throttleBackoffMs: Long = 5_000L,
    private val maxThrottleHoldMs: Long = 15_000L,
    private val maxThrottleFailover: Int = 2,
    private val nowMs: () -> Long = System::currentTimeMillis,
    private val sleepMs: (Long) -> Unit = Thread::sleep
) {
    private val stateLock = Any()
    private var lastGoodHost: String? = null
    private var throttledUntilMs: Long = 0L
    private var throttleLevel: Int = 0
    private val hostThrottledAtMs = mutableMapOf<String, Long>()

    fun postLicense(challengeBytes: ByteArray): ByteArray {
        var attempt = 0
        while (true) {
            awaitThrottleIfShort()
            try {
                val failoverBudget =
                    synchronized(stateLock) {
                        if (throttleLevel == 0) maxThrottleFailover else 0
                    }
                val response = postLicenseOnce(challengeBytes, failoverBudget)
                synchronized(stateLock) {
                    throttleLevel = 0
                    throttledUntilMs = 0L
                }
                return response
            } catch (e: WidevineLicenseHttpException) {
                if (!e.isThrottled) throw e
                val waitMs = enterThrottle(e)
                if (attempt > 0 || waitMs > maxThrottleHoldMs) {
                    throw e
                }
                attempt += 1
            }
        }
    }

    fun postProvision(defaultUrl: String?, requestData: ByteArray): ByteArray {
        val rawDefault = defaultUrl?.trim().orEmpty()
        if (rawDefault.isEmpty()) {
            throw IOException("Widevine Provision 缺少目标地址")
        }
        if (!isAllowedProvisionTarget(rawDefault)) {
            throw IOException("Widevine Provision 地址不在白名单中")
        }
        val signedRequest = URLEncoder.encode(requestData.toString(Charsets.UTF_8), "UTF-8")
        val joiner = if (rawDefault.contains('?')) "&signedRequest=" else "?signedRequest="
        val target = "$rawDefault$joiner$signedRequest"
        val reply =
            transport.post(
                url = target,
                headers = mapOf("Content-Type" to "application/octet-stream"),
                body = ByteArray(0),
                timeoutMs = timeoutMs
            )
        if (reply.status !in 200..299) {
            throw IOException("Widevine 设备初始化失败（HTTP ${reply.status}）")
        }
        return reply.body
    }

    private fun postLicenseOnce(challengeBytes: ByteArray, initialFailoverBudget: Int): ByteArray {
        val session = sessionClient.ensureSession()
        val headers =
            mapOf(
                "Authorization" to "Bearer ${session.webAccessToken}",
                "client-token" to session.clientToken,
                "User-Agent" to SpotifyWebSessionClient.WEB_USER_AGENT,
                "Referer" to "https://open.spotify.com/",
                "Content-Type" to "application/octet-stream"
            )

        var failoverLeft = initialFailoverBudget
        var lastNetworkError: Throwable? = null
        var firstThrottled: WidevineLicenseHttpException? = null

        for (host in licenseHostsOrder()) {
            val url = "https://$host$LICENSE_PATH"
            try {
                val reply =
                    transport.post(
                        url = url,
                        headers = headers,
                        body = challengeBytes,
                        timeoutMs = timeoutMs
                    )
                if (reply.status == 200) {
                    synchronized(stateLock) {
                        lastGoodHost = host
                        hostThrottledAtMs.remove(host)
                    }
                    return reply.body
                }
                if (reply.status == 401) {
                    throw WidevineSessionExpiredException(
                        "Spotify 网页登录已失效（Widevine HTTP 401），请重新导入 sp_dc"
                    )
                }
                val retryAfter = parseRetryAfterMs(reply.headers["retry-after"])
                val error =
                    WidevineLicenseHttpException(
                        statusCode = reply.status,
                        retryAfterMs = retryAfter,
                        message =
                            if (reply.status == 429) {
                                "Spotify Widevine 授权触发限流（HTTP 429），请稍后重试"
                            } else {
                                "Spotify Widevine 授权被拒绝（HTTP ${reply.status}）"
                            }
                    )
                if (reply.status == 429) {
                    synchronized(stateLock) {
                        hostThrottledAtMs[host] = nowMs()
                    }
                    if (firstThrottled == null) firstThrottled = error
                    if (failoverLeft > 0) {
                        failoverLeft -= 1
                        continue
                    }
                }
                throw error
            } catch (e: WidevineSessionExpiredException) {
                throw e
            } catch (e: WidevineLicenseHttpException) {
                throw e
            } catch (e: IOException) {
                lastNetworkError = e
            }
        }
        firstThrottled?.let { throw it }
        throw IOException("所有 Spotify Widevine 授权入口均不可达", lastNetworkError)
    }

    private fun awaitThrottleIfShort() {
        val remaining =
            synchronized(stateLock) {
                (throttledUntilMs - nowMs()).coerceAtLeast(0L)
            }
        if (remaining <= 0L) return
        if (remaining > maxThrottleHoldMs) {
            throw WidevineLicenseHttpException(
                statusCode = 429,
                retryAfterMs = remaining,
                message = "Spotify Widevine 授权限流冷却中（剩余 ${remaining / 1000L}s）"
            )
        }
        sleepMs(remaining)
    }

    private fun enterThrottle(error: WidevineLicenseHttpException): Long =
        synchronized(stateLock) {
            val exp = throttleLevel.coerceIn(0, 4)
            val computed = throttleBackoffMs * (1L shl exp)
            val wait = (error.retryAfterMs ?: computed).coerceIn(1_000L, 60_000L)
            throttledUntilMs = nowMs() + wait
            throttleLevel += 1
            wait
        }

    private fun licenseHostsOrder(): List<String> =
        synchronized(stateLock) {
            val ordered = buildList {
                lastGoodHost?.let { if (it in hosts) add(it) }
                for (h in hosts) {
                    if (h !in this) add(h)
                }
            }
            val clean = ordered.filter { it !in hostThrottledAtMs }
            val limited =
                ordered
                    .filter { it in hostThrottledAtMs }
                    .sortedBy { hostThrottledAtMs[it] ?: 0L }
            clean + limited
        }

    companion object {
        const val LICENSE_PATH = "/widevine-license/v1/audio/license"

        val DEFAULT_HOSTS: List<String> =
            listOf(
                "spclient.wg.spotify.com",
                "gae2-spclient.spotify.com",
                "gew1-spclient.spotify.com",
                "gue1-spclient.spotify.com"
            )

        val ALLOWED_PROVISION_HOSTS: Set<String> =
            setOf(
                "www.googleapis.com",
                "www.googleapis.cn",
                "android.clients.google.com"
            )

        fun isAllowedProvisionTarget(rawUrl: String): Boolean {
            val uri = runCatching { URI(rawUrl) }.getOrNull() ?: return false
            if (!uri.scheme.equals("https", ignoreCase = true)) return false
            val host = uri.host?.lowercase() ?: return false
            if (!uri.userInfo.isNullOrEmpty()) return false
            if (uri.port != -1 && uri.port != 443) return false
            return host in ALLOWED_PROVISION_HOSTS
        }

        fun parseRetryAfterMs(header: String?): Long? {
            val seconds = header?.trim()?.toLongOrNull() ?: return null
            return if (seconds > 0L) seconds * 1_000L else null
        }
    }
}

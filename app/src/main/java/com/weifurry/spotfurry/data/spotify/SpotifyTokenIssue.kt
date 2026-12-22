package com.weifurry.spotfurry.data.spotify

import com.weifurry.spotfurry.data.auth.PairingStep
import java.io.IOException
import java.net.HttpRetryException
import java.net.ProtocolException
import java.security.cert.CertificateException
import javax.net.ssl.SSLException

/** Only fixed labels and valid HTTP status numbers leave the OAuth transport. */
internal class SpotifyTokenIssue private constructor(
    val code: String,
    val explanation: String,
    val transportFailure: Boolean = false
) {
    companion object {
        fun io(step: PairingStep, e: IOException): SpotifyTokenIssue {
            if (e is HttpRetryException && e.responseCode() in 100..599) return http(e.responseCode())
            val kind = e.diagnosticCode()
            val sensitive = generateSequence<Throwable>(e) { it.cause }.take(8).any {
                it is SSLException || it is CertificateException || it is ProtocolException
            }
            val explanation = when (kind) {
                "DNS" -> "手表无法解析 Spotify 登录域名"
                "CERT", "TLS" -> "安全连接失败，请核对手表时间和网络"
                "TIMEOUT" -> "连接 Spotify 登录服务超时"
                "NO-ROUTE", "REFUSED", "CONNECT" -> "手表无法连接 Spotify 登录服务"
                "RESET", "EOF", "PIPE", "SOCKET" -> "Spotify 登录连接中断"
                else -> "与 Spotify 登录服务通信失败"
            }
            return SpotifyTokenIssue("T-${step.name}-$kind", explanation, !sensitive)
        }

        fun http(status: Int): SpotifyTokenIssue {
            if (status !in 100..599) return SpotifyTokenIssue("T-HEAD-PROTOCOL", "未收到有效响应")
            val hint = when (status) {
                in 300..399 -> "登录请求被重定向，请检查网络"
                400, 401 -> "Spotify 拒绝授权，请重新扫码"
                403 -> "Spotify 拒绝本次登录请求"
                429 -> "请求过多，请稍后再试"
                408, in 500..599 -> "Spotify 登录服务暂时不可用"
                else -> "Spotify 登录请求未完成"
            }
            return SpotifyTokenIssue("T-HTTP$status", hint)
        }

        val rejectedCode = SpotifyTokenIssue("T-GRANT", "授权码无效或过期，请重新扫码")
        val invalidResponse = SpotifyTokenIssue("T-FORMAT", "登录响应格式异常")
        val local = SpotifyTokenIssue("T-CLIENT", "手表无法发起登录请求")
    }
}

internal fun Throwable.loginHint(): String {
    val failure = this as? SpotifySessionException ?: return "P3 · 登录处理失败"
    failure.tokenIssue?.let { return "${it.code}\n${it.explanation}" }
    return when (failure.reason) {
        "STORAGE" -> "P3-STORE · 无法安全保存登录"
        "NETWORK" -> "P3-CLIENT · 手表未能完成登录处理"
        "OAUTH" -> "P3-DATA · 授权信息不完整"
        else -> "P3 · ${failure.spotifyHint()}"
    }
}

// Only an explicitly confirmed, separate pairing may use the server exchange.
// Never pass a verifier, code, or refresh token from the failed attempt to it.
internal fun SpotifySession.offerShortLogin(error: Throwable): Boolean =
    error is SpotifySessionException && error.reason == "NETWORK" &&
        error.tokenIssue?.transportFailure == true && canStartShortLogin()

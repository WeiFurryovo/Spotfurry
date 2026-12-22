package com.weifurry.spotfurry.data.applemusic

import com.weifurry.spotfurry.data.auth.PairingHttpClient
import java.net.URI
import java.net.URISyntaxException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString

internal class AppleMusicPairingClient(
    private val httpClient: PairingHttpClient = PairingHttpClient()
) {
    suspend fun startPairing(authBaseUrl: String): Result<AppleMusicPairingStartResponse> =
        pairingRequest("无法创建扫码登录会话") {
            require(isApplePairingBackend(authBaseUrl))
            httpClient.requestJson(
                url = httpClient.endpoint(authBaseUrl, "/api/pairing/start"),
                method = "POST"
            ) {
                decodeFromString<AppleMusicPairingStartResponse>(it)
            }
        }

    suspend fun checkStatus(
        authBaseUrl: String,
        sessionId: String,
        watchSecret: String
    ): Result<AppleMusicPairingStatusResponse> =
        pairingRequest("无法读取扫码登录状态") {
            require(isApplePairingBackend(authBaseUrl))
            require(sessionId.isNotBlank() && watchSecret.isNotBlank())
            httpClient.requestJson(
                url = httpClient.endpoint(
                    authBaseUrl,
                    "/api/pairing/status?sessionId=${httpClient.urlEncode(sessionId)}"
                ),
                method = "GET",
                bearerToken = watchSecret
            ) {
                decodeFromString<AppleMusicPairingStatusResponse>(it)
            }
        }
}

// Never include the URL, a response body or an exception from the transport in a display error.
internal suspend inline fun <T> pairingRequest(message: String, request: () -> T): Result<T> =
    try {
        currentCoroutineContext().ensureActive()
        Result.success(request())
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        currentCoroutineContext().ensureActive()
        Result.failure(IllegalStateException(message))
    }

private const val MAX_URL_BYTES = 1_500
private val shortCode = Regex("[A-Za-z0-9-]{1,16}")

private fun securePairingUri(value: String): URI? {
    if (value.isBlank() || value.toByteArray(Charsets.UTF_8).size > MAX_URL_BYTES) return null
    val uri = try {
        URI(value)
    } catch (_: URISyntaxException) {
        return null
    }
    return uri.takeIf {
        it.scheme.equals("https", ignoreCase = true) && !it.host.isNullOrBlank() &&
            it.rawUserInfo == null && (it.port == -1 || it.port in 1..65535)
    }
}

internal fun isApplePairingBackend(value: String): Boolean {
    val uri = securePairingUri(value) ?: return false
    return uri.rawQuery == null && uri.rawFragment == null
}

// Only a pending state holds the QR and watch secret. A terminal state cannot resume polling.
internal sealed interface ApplePairingState {
    data object Unconfigured : ApplePairingState
    data object Creating : ApplePairingState
    data object Failed : ApplePairingState
    data object Invalid : ApplePairingState
    data object Expired : ApplePairingState
    data object Authorized : ApplePairingState

    class Pending(val session: AppleMusicPairingStartResponse) : ApplePairingState {
        fun afterPoll(
            response: AppleMusicPairingStatusResponse?,
            nowMillis: Long,
            saveToken: (String) -> Unit
        ): ApplePairingState {
            // A status reply can shorten the original deadline, never extend it.
            val deadline = minOf(session.expiresAt, response?.expiresAt ?: session.expiresAt)
            return when {
                deadline <= nowMillis || response?.status == "expired" -> Expired
                response == null -> Failed
                !response.error.isNullOrBlank() -> Invalid
                response.status == "pending" ->
                    if (deadline == session.expiresAt) this else Pending(session.copy(expiresAt = deadline))
                response.status == "authorized" && !response.musicUserToken.isNullOrBlank() -> {
                    saveToken(response.musicUserToken)
                    Authorized
                }
                else -> Invalid
            }
        }
    }
}

internal fun AppleMusicPairingStartResponse?.initialState(nowMillis: Long): ApplePairingState = when {
    this == null -> ApplePairingState.Failed
    expiresAt <= nowMillis -> ApplePairingState.Expired
    sessionId.isBlank() || watchSecret.isBlank() || !shortCode.matches(code) ||
        pollAfterMs <= 0 || securePairingUri(pairUrl) == null -> ApplePairingState.Invalid
    else -> ApplePairingState.Pending(this)
}

@Serializable
internal data class AppleMusicPairingStartResponse(
    val sessionId: String,
    val watchSecret: String,
    val code: String,
    val pairUrl: String,
    val expiresAt: Long,
    val pollAfterMs: Int
) {
    override fun toString(): String = "AppleMusicPairingStartResponse(redacted)"
}

@Serializable
internal data class AppleMusicPairingStatusResponse(
    val status: String,
    val expiresAt: Long? = null,
    val musicUserToken: String? = null,
    val developerToken: String? = null,
    val developerTokenAvailable: Boolean? = null,
    val error: String? = null
) {
    override fun toString(): String = "AppleMusicPairingStatusResponse(redacted)"
}

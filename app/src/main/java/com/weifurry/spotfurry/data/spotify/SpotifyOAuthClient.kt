package com.weifurry.spotfurry.data.spotify

import com.weifurry.spotfurry.data.auth.PairingStep
import java.io.IOException
import java.io.InputStream
import java.net.ProtocolException
import java.net.URL
import java.net.URLEncoder
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import javax.net.ssl.HttpsURLConnection
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.Json

/** One instance per pairing attempt. Only the challenge goes to the pairing service. */
internal class SpotifyPkce {
    private val encoder = Base64.getUrlEncoder().withoutPadding()
    val verifier: String = encoder.encodeToString(ByteArray(32).also(SecureRandom()::nextBytes))
    val challenge: String = encoder.encodeToString(
        MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray(Charsets.US_ASCII))
    )

    override fun toString() = "SpotifyPkce(redacted)"
}

@Serializable
internal class SpotifyGrant(
    @SerialName("access_token") val accessToken: String,
    @SerialName("expires_in") val expiresIn: Int,
    @SerialName("token_type") val tokenType: String,
    @SerialName("refresh_token") val refreshToken: String? = null,
    val scope: String? = null
)

@Serializable
private class OAuthError(val error: String)

internal class SpotifyOAuthResponse(val status: Int, val body: String)

/** Called on SpotifySession's IO dispatcher. The transport is replaceable in offline JVM tests. */
internal class SpotifyOAuthClient(
    private val post: suspend (ByteArray) -> SpotifyOAuthResponse = { postToken(it) }
) {
    private val json = Json { ignoreUnknownKeys = true }

    suspend fun exchange(code: String, clientId: String, redirectUri: String, verifier: String): SpotifyGrant {
        if (code.isBlank() || clientId.isBlank() || redirectUri.isBlank() ||
            !Regex("[A-Za-z0-9._~-]{43,128}").matches(verifier)
        ) throw SpotifySessionException("OAUTH")
        return request(
            "grant_type" to "authorization_code",
            "code" to code,
            "client_id" to clientId,
            "redirect_uri" to redirectUri,
            "code_verifier" to verifier,
            refreshing = false
        )
    }

    suspend fun refresh(clientId: String, refreshToken: String): SpotifyGrant =
        request(
            "grant_type" to "refresh_token",
            "client_id" to clientId,
            "refresh_token" to refreshToken,
            refreshing = true
        )

    private suspend fun request(vararg fields: Pair<String, String>, refreshing: Boolean): SpotifyGrant {
        try {
            val form = fields.joinToString("&") { (key, value) -> "$key=${URLEncoder.encode(value, "UTF-8")}" }
            val bytes = form.toByteArray(Charsets.UTF_8)
            val response = try { post(bytes) } finally { bytes.fill(0) }
            val status = response.status
            if (status != 200) {
                val issue = SpotifyTokenIssue.http(status)
                when (status) {
                    429 -> throw SpotifySessionException("RATE_LIMIT", issue)
                    408, in 500..599 -> throw SpotifySessionException("NETWORK", issue)
                    400 -> {
                        val rejected = try {
                            json.decodeFromString<OAuthError>(response.body).error == "invalid_grant"
                        } catch (_: IllegalArgumentException) { false }
                        // A rejected *code* must never invalidate the user's previous login.
                        if (rejected && refreshing) throw SpotifySessionException("EXPIRED")
                        if (rejected) throw SpotifySessionException("OAUTH", SpotifyTokenIssue.rejectedCode)
                    }
                }
                throw SpotifySessionException("OAUTH", issue)
            }
            val grant = json.decodeFromString<SpotifyGrant>(response.body)
            if (!grant.tokenType.equals("Bearer", ignoreCase = true) || grant.expiresIn <= 0 ||
                !grant.accessToken.isToken() || (!refreshing && grant.refreshToken == null) ||
                grant.refreshToken?.isToken() == false
            ) throw SpotifySessionException("OAUTH", SpotifyTokenIssue.invalidResponse)
            return grant
        } catch (e: CancellationException) {
            throw e
        } catch (e: SpotifySessionException) {
            throw e
        } catch (e: IOException) {
            throw SpotifySessionException("NETWORK", SpotifyTokenIssue.io(PairingStep.SEND, e))
        } catch (_: Exception) {
            // Decoder exceptions can include the entire response. Don't chain or log them.
            throw SpotifySessionException("OAUTH", SpotifyTokenIssue.invalidResponse)
        }
    }
}

internal fun String.isToken(): Boolean = isNotEmpty() && all { it in '!'..'~' }

private inline fun <T> tokenStep(step: PairingStep, action: () -> T): T = try {
    action()
} catch (e: CancellationException) {
    throw e
} catch (e: SpotifySessionException) {
    throw e
} catch (e: IOException) {
    throw SpotifySessionException("NETWORK", SpotifyTokenIssue.io(step, e))
} catch (_: Exception) {
    throw SpotifySessionException("OAUTH", SpotifyTokenIssue.local)
}

// No redirects, proxy fallback or automatic replay of a one-use authorization code.
internal fun postToken(
    form: ByteArray,
    open: () -> HttpsURLConnection = {
        URL("https://accounts.spotify.com/api/token").openConnection() as HttpsURLConnection
    }
): SpotifyOAuthResponse {
    val connection = tokenStep(PairingStep.LINK, open)
    try {
        tokenStep(PairingStep.LINK) {
            connection.instanceFollowRedirects = false
            connection.useCaches = false
            connection.connectTimeout = 15_000
            connection.readTimeout = 15_000
            connection.requestMethod = "POST"
            connection.doOutput = true
            connection.setFixedLengthStreamingMode(form.size)
            connection.setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
            connection.setRequestProperty("Accept", "application/json")
            connection.setRequestProperty("User-Agent", "Spotfurry/0.1.0 (Wear OS)")
            connection.connect()
        }
        tokenStep(PairingStep.SEND) { connection.outputStream.use { it.write(form) } }
        val status = tokenStep(PairingStep.HEAD) {
            connection.responseCode.also { if (it !in 100..599) throw ProtocolException("No status") }
        }
        val body = tokenStep(PairingStep.BODY) {
            when (status) {
                200 -> connection.inputStream.readBody()
                400 -> connection.errorStream?.readBody().orEmpty()
                else -> ""
            }
        }
        return SpotifyOAuthResponse(status, body)
    } finally {
        connection.disconnect()
    }
}

private fun InputStream.readBody(): String = bufferedReader(Charsets.UTF_8).use { reader ->
    val text = CharArray(32 * 1024)
    var used = 0
    while (used < text.size) {
        val n = reader.read(text, used, text.size - used)
        if (n == -1) return@use String(text, 0, used)
        used += n
    }
    throw SpotifySessionException("OAUTH", SpotifyTokenIssue.invalidResponse)
}

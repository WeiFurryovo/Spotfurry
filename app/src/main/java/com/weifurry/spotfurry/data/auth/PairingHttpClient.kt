package com.weifurry.spotfurry.data.auth

import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.ProtocolException
import java.net.URL
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

// Only fixed labels and numeric codes leave the transport layer as display text.
internal class PairingHttpError(val status: Int, val cloudflareCode: Int? = null) :
    IOException("HTTP $status" + (cloudflareCode?.let { " · CF $it" } ?: ""))

internal class PairingFormatError : IOException("Invalid pairing response")

// Labels describe the operation in progress, not a guessed wire-level cause.
internal enum class PairingStep { LINK, SEND, HEAD, BODY }

internal class PairingIoError(val step: PairingStep, cause: IOException) :
    IOException("Pairing I/O: ${step.name}", cause)

private inline fun <T> atStep(step: PairingStep, action: () -> T): T =
    try {
        action()
    } catch (e: PairingFormatError) {
        throw e
    } catch (e: IOException) {
        throw PairingIoError(step, e)
    }

internal class PairingHttpClient(
    private val json: Json = Json { ignoreUnknownKeys = true },
    private val dispatcher: CoroutineDispatcher = Dispatchers.IO
) {
    suspend fun <T> requestJson(
        url: URL,
        method: String,
        bearerToken: String? = null,
        timeoutMs: Int = CONNECTION_TIMEOUT_MS,
        pkceChallenge: String? = null,
        onServerDate: ((Long) -> Unit)? = null,
        decode: Json.(String) -> T
    ): T = withContext(dispatcher) {
        val connection = atStep(PairingStep.LINK) { url.openConnection() as HttpURLConnection }
        try {
            connection.requestMethod = method
            connection.instanceFollowRedirects = false
            connection.useCaches = false
            connection.connectTimeout = timeoutMs
            connection.readTimeout = timeoutMs
            connection.setRequestProperty("Accept", "application/json")
            connection.setRequestProperty("User-Agent", "Spotfurry/0.1.0 (Wear OS)")
            bearerToken?.let { connection.setRequestProperty("Authorization", "Bearer $it") }
            pkceChallenge?.let {
                require(method == "POST" && it.matches(Regex("[A-Za-z0-9_-]{43}")))
                connection.setRequestProperty("X-Spotfurry-PKCE", it)
            }
            if (method == "POST") {
                connection.doOutput = true
                connection.setFixedLengthStreamingMode(0)
            }
            atStep(PairingStep.LINK) { connection.connect() }
            if (method == "POST") {
                // No request body. Closing the output completes the empty upload.
                atStep(PairingStep.SEND) { connection.outputStream.use { } }
            }
            val status = atStep(PairingStep.HEAD) {
                connection.responseCode.also {
                    if (it !in 100..599) throw ProtocolException("Invalid status line")
                }
            }
            if (status !in 200..299) {
                val edgeCode = try {
                    connection.errorStream?.use { stream ->
                        val obj = json.parseToJsonElement(stream.readLimited()) as? JsonObject
                        (obj?.get("error_code") as? JsonPrimitive)?.content?.toIntOrNull()
                            ?.takeIf { it in 1000..1999 }
                    }
                } catch (_: IOException) {
                    null
                } catch (_: IllegalArgumentException) {
                    null
                }
                throw PairingHttpError(status, edgeCode)
            }
            if (onServerDate != null && url.protocol == "https") {
                val serverMs = try { connection.date } catch (_: IllegalArgumentException) { 0L }
                if (serverMs > 0L) onServerDate(serverMs)
            }
            val body = atStep(PairingStep.BODY) { connection.inputStream.use { it.readLimited() } }
            if (!body.trimStart().startsWith('{')) throw PairingFormatError()
            try {
                json.decode(body)
            } catch (_: IllegalArgumentException) {
                // Some serializer errors contain a raw fragment of the input.
                throw PairingFormatError()
            }
        } finally {
            connection.disconnect()
        }
    }

    fun endpoint(baseUrl: String, pathAndQuery: String): URL =
        URL("${baseUrl.trimEnd('/')}$pathAndQuery")

    fun urlEncode(value: String): String = URLEncoder.encode(value, StandardCharsets.UTF_8.name())

    private fun InputStream.readLimited(): String {
        val reader = bufferedReader(Charsets.UTF_8)
        val block = CharArray(2048)
        val result = StringBuilder()
        while (true) {
            val n = reader.read(block)
            if (n < 0) return result.toString()
            if (result.length + n > MAX_RESPONSE_CHARS) throw PairingFormatError()
            result.append(block, 0, n)
        }
    }

    private companion object {
        const val CONNECTION_TIMEOUT_MS = 15_000
        const val MAX_RESPONSE_CHARS = 32 * 1024
    }
}

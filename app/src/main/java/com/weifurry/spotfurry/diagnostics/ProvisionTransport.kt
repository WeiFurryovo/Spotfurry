package com.weifurry.spotfurry.diagnostics

import java.net.CookieHandler
import java.net.URI
import javax.net.ssl.HttpsURLConnection

/** Media3 1.11.2 HttpMediaDrmCallback.executeProvisionRequest wire format, with no redirects. */
internal class ProvisionTransport(
    private val connect: (URI) -> HttpsURLConnection = { it.toURL().openConnection() as HttpsURLConnection },
    private val hasCookies: () -> Boolean = { CookieHandler.getDefault() != null },
    private val clock: () -> Long = System::nanoTime
) {
    fun post(request: SystemProvisionRequest, checkActive: () -> Unit): ByteArray {
        val start = clock()
        fun check() {
            checkActive()
            if (clock() - start >= TOTAL_NS) throw ProvisionFailure(ProvisionIssue.TIMEOUT)
        }
        check()
        val uri = endpoint(request.address) ?: throw ProvisionFailure(ProvisionIssue.ADDRESS)
        if (hasCookies()) throw ProvisionFailure(ProvisionIssue.COOKIES)
        val data = request.data
        // Widevine supplies JSON-safe signed text. Never log or re-encode its payload.
        if (data.size !in 1..LIMIT || data.any { it.toInt() !in 33..126 || it == 34.toByte() || it == 92.toByte() }) {
            throw ProvisionFailure(ProvisionIssue.REQUEST)
        }
        val http = connect(uri)
        try {
            http.useCaches = false
            http.instanceFollowRedirects = false
            http.connectTimeout = 8_000
            http.readTimeout = 10_000
            http.requestMethod = "POST"
            http.doOutput = true
            http.setRequestProperty("Cache-Control", "no-store")
            http.setRequestProperty("Accept-Encoding", "identity")
            http.setRequestProperty("Content-Type", "application/json; charset=utf-8")
            http.setFixedLengthStreamingMode(PREFIX.size + data.size + SUFFIX.size)
            check()
            http.outputStream.use {
                check()
                it.write(PREFIX)
                it.write(data)
                it.write(SUFFIX)
            }
            check()
            val code = http.responseCode
            if (code in 300..399) throw ProvisionFailure(ProvisionIssue.REDIRECT, code)
            if (code != 200) throw ProvisionFailure(ProvisionIssue.HTTP, code.takeIf { it in 100..599 })
            val length = http.contentLengthLong
            if (length == 0L || length > LIMIT) throw ProvisionFailure(ProvisionIssue.RESPONSE)
            val bytes = ByteArray(if (length > 0) length.toInt() + 1 else LIMIT + 1)
            try {
                var count = 0
                http.inputStream.use { stream ->
                    while (count < bytes.size) {
                        check()
                        val n = stream.read(bytes, count, bytes.size - count)
                        if (n < 0) break
                        if (n == 0) throw ProvisionFailure(ProvisionIssue.RESPONSE)
                        count += n
                    }
                }
                check()
                if (count == 0 || count == bytes.size || (length > 0 && length != count.toLong())) {
                    throw ProvisionFailure(ProvisionIssue.RESPONSE)
                }
                return bytes.copyOf(count)
            } finally {
                bytes.fill(0)
            }
        } finally {
            http.disconnect()
        }
    }

    // The system URL may carry its own query. Do not append anything or use a fallback host.
    private fun endpoint(value: String): URI? {
        if (value.length !in 1..8192) return null
        val uri = runCatching { URI(value) }.getOrNull() ?: return null
        val host = uri.host ?: return null
        if (!uri.scheme.equals("https", true) || uri.rawUserInfo != null || uri.rawFragment != null ||
            (uri.rawAuthority != host && uri.rawAuthority != "$host:443") || host.isBlank()
        ) return null
        return uri
    }

    private companion object {
        const val LIMIT = 512 * 1024
        const val TOTAL_NS = 25_000_000_000L
        val PREFIX = "{\"signedRequest\":\"".encodeToByteArray()
        val SUFFIX = "\"}".encodeToByteArray()
    }
}

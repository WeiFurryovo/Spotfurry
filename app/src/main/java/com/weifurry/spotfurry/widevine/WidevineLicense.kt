package com.weifurry.spotfurry.widevine

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.CookieHandler
import java.net.URI
import javax.net.ssl.HttpsURLConnection

/** Only the app-confirmed server receives the CDM request. No embedded URLs or Web API headers. */
internal class WidevineLicense(
    private val server: () -> URI,
    private val connect: (URI) -> HttpsURLConnection = { it.toURL().openConnection() as HttpsURLConnection }
) {
    constructor(input: WidevineInput, connect: () -> HttpsURLConnection = {
        input.server.toURL().openConnection() as HttpsURLConnection
    }) : this({ input.server }, { connect() })
    @Volatile private var closed = false
    @Volatile private var inFlight: HttpsURLConnection? = null

    fun close() {
        closed = true
        runCatching { inFlight?.disconnect() }
    }

    @Throws(IOException::class)
    fun request(challenge: ByteArray): ByteArray {
        if (closed || challenge.isEmpty() || challenge.size > LIMIT) throw IOException("Unavailable request")
        if (CookieHandler.getDefault() != null) throw IOException("Unexpected cookie handler")
        val http = connect(server())
        inFlight = http
        try {
            if (closed) throw IOException("Session closed")
            http.instanceFollowRedirects = false
            http.useCaches = false
            http.connectTimeout = 7_000
            http.readTimeout = 8_000
            http.requestMethod = "POST"
            http.doOutput = true
            http.setFixedLengthStreamingMode(challenge.size)
            http.setRequestProperty("Cache-Control", "no-store")
            http.setRequestProperty("Content-Type", "application/octet-stream")
            http.outputStream.use {
                if (closed) throw IOException("Session closed")
                it.write(challenge)
            }
            if (http.responseCode != 200 || http.contentLengthLong > LIMIT) throw IOException("License unavailable")
            val response = http.inputStream.use { readBounded(it) }
            if (closed || response.isEmpty()) throw IOException("Unavailable response")
            return response
        } finally {
            inFlight = null
            http.disconnect()
        }
    }

    private fun readBounded(stream: InputStream): ByteArray {
        val out = ByteArrayOutputStream()
        val block = ByteArray(8192)
        while (!closed) {
            val count = stream.read(block)
            if (count < 0) return out.toByteArray()
            if (count == 0 || out.size() + count > LIMIT) throw IOException("Invalid response")
            out.write(block, 0, count)
        }
        throw IOException("Session closed")
    }

    private companion object { const val LIMIT = 512 * 1024 }
}

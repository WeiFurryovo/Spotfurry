package com.weifurry.spotfurry.watch

import android.content.Context
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext

internal class WatchPage {
    @Volatile private var socket: ServerSocket? = null

    suspend fun serve(context: Context, load: (String) -> Unit) = withContext(Dispatchers.IO) {
        val nonce = UUID.randomUUID().toString()
        val path = "/spotfurry/${UUID.randomUUID()}"
        val html = context.assets.open("watch-player.html").bufferedReader().use { it.readText() }
            .replace("__PAGE_NONCE__", nonce).toByteArray()
        val headers = listOf(
            "HTTP/1.1 200 OK",
            "Connection: close",
            "Cache-Control: no-store",
            "Content-Type: text/html; charset=utf-8",
            "Content-Length: ${html.size}",
            "Referrer-Policy: no-referrer",
            "X-Content-Type-Options: nosniff",
            "Content-Security-Policy: default-src 'none'; base-uri 'none'; form-action 'none'; frame-ancestors 'none'; " +
                "style-src 'unsafe-inline'; script-src 'nonce-$nonce' https://sdk.scdn.co/spotify-player.js; " +
                "frame-src https://sdk.scdn.co; worker-src blob: https://sdk.scdn.co; img-src https://i.scdn.co; " +
                "media-src blob: https://*.scdn.co https://*.spotifycdn.com; " +
                "connect-src https://*.spotify.com wss://*.spotify.com https://*.scdn.co https://*.spotifycdn.com"
        ).joinToString("\r\n", postfix = "\r\n\r\n").toByteArray()
        ServerSocket(0, 2, InetAddress.getByName("127.0.0.1")).use { server ->
            socket = server
            val host = "127.0.0.1:${server.localPort}"
            server.soTimeout = 45_000
            withContext(Dispatchers.Main.immediate) { load("http://$host$path") }
            while (isActive && !server.isClosed) {
                val client = server.accept()
                try {
                    client.use {
                        it.soTimeout = 1_500
                        if (it.isPageRequest(host, path)) {
                            it.getOutputStream().apply { write(headers); write(html); flush() }
                            return@withContext
                        }
                    }
                } catch (_: IOException) {
                    continue
                }
            }
        }
    }

    fun close() { runCatching { socket?.close() } }

    private fun Socket.isPageRequest(host: String, path: String): Boolean {
        val input = getInputStream().buffered()
        val request = StringBuilder()
        while (request.length < 8192) {
            val next = input.read()
            if (next == -1) return false
            request.append(next.toChar())
            if (request.endsWith("\r\n\r\n")) {
                val lines = request.lines()
                return lines.first() == "GET $path HTTP/1.1" &&
                    lines.filter { it.startsWith("host:", ignoreCase = true) }.singleOrNull()
                        ?.substringAfter(':')?.trim() == host
            }
        }
        return false
    }
}

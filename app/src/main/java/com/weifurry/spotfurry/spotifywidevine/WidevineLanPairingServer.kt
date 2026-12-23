package com.weifurry.spotfurry.spotifywidevine

import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.net.URLDecoder
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicBoolean

internal data class LanPairingEndpoint(
    val url: String,
    val host: String,
    val port: Int,
    val token: String,
    val isLoopbackOnly: Boolean
)

/**
 * Ephemeral on-watch LAN HTTP pairing server for importing `sp_dc` from a phone/PC browser
 * on the same Wi-Fi without any external server, relay, or Watch WebView.
 *
 * Protected by a 128-bit one-time pairing token embedded in the watch QR code.
 * Automatically rejects oversized requests and shuts down as soon as pairing succeeds or the UI closes.
 */
internal class WidevineLanPairingServer(
    private val bindAddress: InetAddress? = null,
    private val onCredentialsSubmitted: (spDcRaw: String, userAgentRaw: String?) -> Result<String>
) : Closeable {
    private val running = AtomicBoolean(false)
    private var serverSocket: ServerSocket? = null
    private var acceptThread: Thread? = null

    fun start(): LanPairingEndpoint {
        check(running.compareAndSet(false, true)) { "Pairing server is already running" }
        val token = generatePairingToken()
        val lanIp = findPreferredLanIpv4()
        val socket =
            if (bindAddress != null) {
                ServerSocket(0, 8, bindAddress)
            } else {
                ServerSocket(0, 8)
            }
        serverSocket = socket
        val port = socket.localPort
        val displayHost =
            when {
                bindAddress != null -> bindAddress.hostAddress ?: "127.0.0.1"
                lanIp != null -> lanIp
                else -> "127.0.0.1"
            }
        val isLoopbackOnly = displayHost == "127.0.0.1"
        val url = "http://$displayHost:$port/?k=$token"

        val worker =
            Thread(
                { acceptLoop(socket, token) },
                "spotfurry-wv-pair"
            ).apply {
                isDaemon = true
                start()
            }
        acceptThread = worker
        return LanPairingEndpoint(
            url = url,
            host = displayHost,
            port = port,
            token = token,
            isLoopbackOnly = isLoopbackOnly
        )
    }

    override fun close() {
        running.set(false)
        runCatching { serverSocket?.close() }
        serverSocket = null
        acceptThread = null
    }

    private fun acceptLoop(server: ServerSocket, expectedToken: String) {
        while (running.get() && !server.isClosed) {
            val client =
                try {
                    server.accept()
                } catch (_: SocketException) {
                    break
                } catch (_: Exception) {
                    if (!running.get()) break
                    continue
                }
            val handler =
                Thread(
                    { handleClient(client, expectedToken) },
                    "spotfurry-wv-pair-conn"
                )
            handler.isDaemon = true
            handler.start()
        }
    }

    private fun handleClient(socket: Socket, expectedToken: String) {
        socket.use { conn ->
            conn.soTimeout = SOCKET_TIMEOUT_MS
            val input = BufferedInputStream(conn.getInputStream())
            val req = readHttpRequest(input) ?: return
            val path = req.target.substringBefore('?')
            val query = req.target.substringAfter('?', "")
            val queryParams = parseFormParams(query)

            when {
                req.method == "GET" && (path == "/" || path == "/pair") -> {
                    val provided = queryParams["k"].orEmpty()
                    if (!constantTimeEquals(provided, expectedToken)) {
                        writeHtml(conn, 403, "Forbidden", errorPageHtml("配对链接令牌无效，请重新扫描手表二维码。", null))
                        return
                    }
                    writeHtml(conn, 200, "OK", pairingFormHtml(expectedToken))
                }
                req.method == "POST" && path == "/submit" -> {
                    val form = parseFormParams(req.body.toString(Charsets.UTF_8))
                    val provided = form["k"].orEmpty()
                    if (!constantTimeEquals(provided, expectedToken)) {
                        writeHtml(conn, 403, "Forbidden", errorPageHtml("配对会话已失效，请重新扫描手表二维码。", null))
                        return
                    }
                    val spDcRaw = form["sp_dc"].orEmpty()
                    val userAgentRaw = form["user_agent"]
                    val outcome = onCredentialsSubmitted(spDcRaw, userAgentRaw)
                    outcome
                        .onSuccess { msg ->
                            writeHtml(conn, 200, "OK", successPageHtml(msg))
                        }
                        .onFailure { err ->
                            val detail = err.message?.take(240) ?: "校验失败，请检查 sp_dc 是否完整有效"
                            writeHtml(conn, 400, "Bad Request", errorPageHtml(detail, "/?k=$expectedToken"))
                        }
                }
                else -> {
                    writeHtml(conn, 404, "Not Found", errorPageHtml("页面不存在", null))
                }
            }
        }
    }

    private fun readHttpRequest(input: BufferedInputStream): ParsedHttpRequest? {
        val headerBytes = ByteArrayOutputStream()
        var matched = 0
        while (headerBytes.size() < MAX_HEADER_BYTES) {
            val b = input.read()
            if (b == -1) return null
            headerBytes.write(b)
            matched =
                when {
                    matched == 0 && b == '\r'.code -> 1
                    matched == 1 && b == '\n'.code -> 2
                    matched == 2 && b == '\r'.code -> 3
                    matched == 3 && b == '\n'.code -> 4
                    b == '\r'.code -> 1
                    else -> 0
                }
            if (matched == 4) break
        }
        if (matched != 4) return null

        val headerText = headerBytes.toString(Charsets.ISO_8859_1.name())
        val lines = headerText.split("\r\n")
        val requestLine = lines.firstOrNull()?.split(' ') ?: return null
        if (requestLine.size < 2) return null
        val method = requestLine[0].uppercase()
        val target = requestLine[1]

        var contentLength = 0
        for (i in 1 until lines.size) {
            val line = lines[i]
            val idx = line.indexOf(':')
            if (idx <= 0) continue
            val name = line.substring(0, idx).trim().lowercase()
            if (name == "content-length") {
                contentLength = line.substring(idx + 1).trim().toIntOrNull() ?: 0
            }
        }
        if (contentLength < 0 || contentLength > MAX_BODY_BYTES) return null

        val body = ByteArray(contentLength)
        var offset = 0
        while (offset < contentLength) {
            val read = input.read(body, offset, contentLength - offset)
            if (read <= 0) break
            offset += read
        }
        return ParsedHttpRequest(method = method, target = target, body = body.copyOf(offset))
    }

    private fun writeHtml(socket: Socket, status: Int, reason: String, html: String) {
        val bodyBytes = html.toByteArray(Charsets.UTF_8)
        val headers =
            buildString {
                append("HTTP/1.1 ").append(status).append(' ').append(reason).append("\r\n")
                append("Content-Type: text/html; charset=utf-8\r\n")
                append("Content-Length: ").append(bodyBytes.size).append("\r\n")
                append("Cache-Control: no-store\r\n")
                append("Referrer-Policy: no-referrer\r\n")
                append("Connection: close\r\n\r\n")
            }.toByteArray(Charsets.ISO_8859_1)
        val out = socket.getOutputStream()
        out.write(headers)
        out.write(bodyBytes)
        out.flush()
    }

    companion object {
        private const val SOCKET_TIMEOUT_MS = 10_000
        private const val MAX_HEADER_BYTES = 16 * 1024
        private const val MAX_BODY_BYTES = 32 * 1024

        internal fun findPreferredLanIpv4(): String? {
            val candidates = mutableListOf<String>()
            runCatching {
                val ifaces = NetworkInterface.getNetworkInterfaces() ?: return null
                while (ifaces.hasMoreElements()) {
                    val iface = ifaces.nextElement()
                    if (!iface.isUp || iface.isLoopback || iface.isVirtual) continue
                    val addrs = iface.inetAddresses
                    while (addrs.hasMoreElements()) {
                        val addr = addrs.nextElement()
                        if (addr is Inet4Address && !addr.isLoopbackAddress && addr.isSiteLocalAddress) {
                            addr.hostAddress?.let { candidates += it }
                        }
                    }
                }
            }
            return candidates.firstOrNull { it.startsWith("192.168.") }
                ?: candidates.firstOrNull { it.startsWith("10.") }
                ?: candidates.firstOrNull()
        }

        internal fun parseFormParams(raw: String): Map<String, String> {
            if (raw.isBlank()) return emptyMap()
            val out = mutableMapOf<String, String>()
            for (pair in raw.split('&')) {
                if (pair.isEmpty()) continue
                val eq = pair.indexOf('=')
                val key =
                    runCatching {
                        URLDecoder.decode(if (eq >= 0) pair.substring(0, eq) else pair, "UTF-8")
                    }.getOrNull() ?: continue
                val value =
                    if (eq >= 0) {
                        runCatching { URLDecoder.decode(pair.substring(eq + 1), "UTF-8") }.getOrDefault("")
                    } else {
                        ""
                    }
                out[key] = value
            }
            return out
        }

        private fun generatePairingToken(): String {
            val bytes = ByteArray(16)
            SecureRandom().nextBytes(bytes)
            return bytes.joinToString("") { "%02x".format(it) }
        }

        private fun constantTimeEquals(a: String, b: String): Boolean {
            if (a.isEmpty() || b.isEmpty()) return false
            return MessageDigest.isEqual(
                a.toByteArray(Charsets.UTF_8),
                b.toByteArray(Charsets.UTF_8)
            )
        }

        private fun escapeHtml(text: String): String =
            text
                .replace("&", "&amp;")
                .replace("<", "&lt;")
                .replace(">", "&gt;")
                .replace("\"", "&quot;")

        private fun pairingFormHtml(token: String): String =
            """
            <!doctype html>
            <html lang="zh-CN">
            <head>
              <meta charset="utf-8">
              <meta name="viewport" content="width=device-width,initial-scale=1">
              <title>Spotfurry Widevine 配对</title>
              <style>
                body{font-family:system-ui,-apple-system,sans-serif;background:#111;color:#f3f4f6;margin:0;padding:20px;line-height:1.5}
                .card{max-width:520px;margin:0 auto;background:#1c1c1e;border-radius:16px;padding:20px;border:1px solid #2c2c2e}
                h1{font-size:19px;margin:0 0 8px;color:#1db954}
                p,li{font-size:14px;color:#d1d5db}
                ol{padding-left:20px;margin:10px 0 16px}
                label{display:block;font-size:13px;font-weight:600;margin:12px 0 6px}
                textarea,input{width:100%;box-sizing:border-box;background:#111;color:#fff;border:1px solid #3f3f46;border-radius:10px;padding:10px;font-size:14px}
                textarea{min-height:110px;font-family:monospace}
                button{width:100%;margin-top:16px;padding:12px;border:0;border-radius:10px;background:#1db954;color:#000;font-weight:700;font-size:15px}
                .note{font-size:12px;color:#9ca3af;margin-top:12px}
              </style>
            </head>
            <body>
              <div class="card">
                <h1>Spotfurry 手表 Widevine 配对</h1>
                <p>此页面由你的手表在本地 Wi-Fi 直接提供，零外部服务器。配对成功后凭证加密存入手表 Keystore，本页面立即关闭。</p>
                <ol>
                  <li>在电脑或手机浏览器登录 <b>open.spotify.com</b>（免费或 Premium 账号均可）。</li>
                  <li>打开开发者工具或 Cookie 插件，复制名为 <b>sp_dc</b> 的 Cookie 值（也支持直接粘贴整段 <code>Cookie:</code> 请求头）。</li>
                  <li>粘贴到下方并点击提交，手表会立刻直连 Spotify 校验并保存。</li>
                </ol>
                <form method="post" action="/submit">
                  <input type="hidden" name="k" value="${escapeHtml(token)}">
                  <label for="sp_dc">sp_dc Cookie（必填）</label>
                  <textarea id="sp_dc" name="sp_dc" required placeholder="粘贴 sp_dc 值或 sp_dc=..."></textarea>
                  <label for="user_agent">浏览器 User-Agent（选填，留空使用内置默认值）</label>
                  <input id="user_agent" name="user_agent" placeholder="可选：仅在登录校验被拒时填写">
                  <button type="submit">校验并发送到手表</button>
                </form>
                <p class="note">仅用于你的个人手表本机直连 Spotify Widevine 播放，切勿分享给他人。</p>
              </div>
            </body>
            </html>
            """.trimIndent()

        private fun successPageHtml(message: String): String =
            """
            <!doctype html>
            <html lang="zh-CN">
            <head>
              <meta charset="utf-8">
              <meta name="viewport" content="width=device-width,initial-scale=1">
              <title>配对成功</title>
              <style>body{font-family:system-ui,sans-serif;background:#111;color:#f3f4f6;padding:24px}.card{max-width:480px;margin:0 auto;background:#1c1c1e;border-radius:16px;padding:20px;border:1px solid #1db954}h1{color:#1db954;font-size:20px;margin:0 0 10px}</style>
            </head>
            <body>
              <div class="card">
                <h1>手表配对成功</h1>
                <p>${escapeHtml(message)}</p>
                <p>现在可以关闭此页面，回到手表 Spotfurry 选歌播放。</p>
              </div>
            </body>
            </html>
            """.trimIndent()

        private fun errorPageHtml(message: String, retryPath: String?): String =
            """
            <!doctype html>
            <html lang="zh-CN">
            <head>
              <meta charset="utf-8">
              <meta name="viewport" content="width=device-width,initial-scale=1">
              <title>配对失败</title>
              <style>body{font-family:system-ui,sans-serif;background:#111;color:#f3f4f6;padding:24px}.card{max-width:480px;margin:0 auto;background:#1c1c1e;border-radius:16px;padding:20px;border:1px solid #ef4444}h1{color:#f87171;font-size:20px;margin:0 0 10px}a{display:inline-block;margin-top:12px;color:#1db954}</style>
            </head>
            <body>
              <div class="card">
                <h1>配对未完成</h1>
                <p>${escapeHtml(message)}</p>
                ${if (retryPath != null) """<a href="${escapeHtml(retryPath)}">返回重新输入</a>""" else ""}
              </div>
            </body>
            </html>
            """.trimIndent()
    }
}

private data class ParsedHttpRequest(
    val method: String,
    val target: String,
    val body: ByteArray
)

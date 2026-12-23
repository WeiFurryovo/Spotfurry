package com.weifurry.spotfurry.spotifysoloist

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

internal data class SoloistLanPairingEndpoint(
    val url: String,
    val host: String,
    val port: Int,
    val token: String,
    val isLoopbackOnly: Boolean
)

/**
 * Ephemeral on-watch LAN HTTP pairing server for sending a private Soloist Bridge server URL
 * and Bridge Token from a phone/PC browser on the same Wi-Fi to the watch.
 *
 * Protected by a 128-bit one-time pairing token `k` embedded in the watch QR code and verified
 * in constant time. Rejects oversized requests and shuts down once pairing succeeds or the UI closes.
 */
internal class SoloistLanPairingServer(
    private val bindAddress: InetAddress? = null,
    private val onConfigSubmitted: (baseUrlRaw: String, tokenRaw: String) -> Result<String>
) : Closeable {
    private val running = AtomicBoolean(false)
    private var serverSocket: ServerSocket? = null
    private var acceptThread: Thread? = null

    fun start(): SoloistLanPairingEndpoint {
        check(running.compareAndSet(false, true)) { "Soloist pairing server is already running" }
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
                "spotfurry-soloist-pair"
            ).apply {
                isDaemon = true
                start()
            }
        acceptThread = worker
        return SoloistLanPairingEndpoint(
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
                    "spotfurry-soloist-pair-conn"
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
                        writeHtml(
                            conn,
                            403,
                            "Forbidden",
                            errorPageHtml("配对链接令牌无效，请重新扫描手表二维码。", null)
                        )
                        return
                    }
                    writeHtml(conn, 200, "OK", pairingFormHtml(expectedToken))
                }
                req.method == "POST" && path == "/submit" -> {
                    val form = parseFormParams(req.body.toString(Charsets.UTF_8))
                    val provided = form["k"].orEmpty()
                    if (!constantTimeEquals(provided, expectedToken)) {
                        writeHtml(
                            conn,
                            403,
                            "Forbidden",
                            errorPageHtml("配对会话已失效，请重新扫描手表二维码。", null)
                        )
                        return
                    }
                    val quickRaw = form["quick_input"].orEmpty().trim()
                    val urlRaw = (form["base_url"] ?: form["url"]).orEmpty().trim()
                    val tokenRaw = (form["token"] ?: form["bridge_token"]).orEmpty().trim()
                    val (submittedUrl, submittedToken) =
                        if (quickRaw.isNotEmpty() && (urlRaw.isEmpty() || tokenRaw.isEmpty())) {
                            quickRaw to ""
                        } else {
                            urlRaw to tokenRaw
                        }
                    val outcome = onConfigSubmitted(submittedUrl, submittedToken)
                    outcome
                        .onSuccess { msg ->
                            writeHtml(conn, 200, "OK", successPageHtml(msg))
                        }
                        .onFailure { err ->
                            val detail =
                                err.message?.take(240) ?: "校验失败，请检查服务器域名与 Bridge Token"
                            writeHtml(
                                conn,
                                400,
                                "Bad Request",
                                errorPageHtml(detail, "/?k=$expectedToken")
                            )
                        }
                }
                else -> {
                    writeHtml(conn, 404, "Not Found", errorPageHtml("页面不存在", null))
                }
            }
        }
    }

    private fun readHttpRequest(input: BufferedInputStream): ParsedSoloistHttpRequest? {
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
        return ParsedSoloistHttpRequest(method = method, target = target, body = body.copyOf(offset))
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
                append("X-Content-Type-Options: nosniff\r\n")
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
              <title>Spotfurry 云端 Soloist 配对</title>
              <style>
                body{font-family:system-ui,-apple-system,sans-serif;background:#0b0b0c;color:#f3f4f6;margin:0;padding:20px;line-height:1.5}
                .card{max-width:520px;margin:0 auto;background:#18181b;border-radius:16px;padding:20px;border:1px solid #27272a}
                h1{font-size:19px;margin:0 0 8px;color:#1ed760}
                p{font-size:14px;color:#d4d4d8;margin:6px 0 12px}
                label{display:block;font-size:13px;font-weight:600;margin:12px 0 6px;color:#e4e4e7}
                textarea,input{width:100%;box-sizing:border-box;background:#09090b;color:#fff;border:1px solid #3f3f46;border-radius:10px;padding:10px;font-size:14px}
                textarea{min-height:84px;font-family:monospace}
                .divider{text-align:center;color:#71717a;font-size:12px;margin:14px 0 4px}
                button{width:100%;margin-top:16px;padding:12px;border:0;border-radius:10px;background:#1ed760;color:#000;font-weight:700;font-size:15px}
                .note{font-size:12px;color:#a1a1aa;margin-top:12px}
              </style>
            </head>
            <body>
              <div class="card">
                <h1>Spotfurry 云端 Soloist 配对</h1>
                <p>此页面由你的手表在本地 Wi-Fi 直接提供。配置通过校验后加密存入手表 Keystore，本页面立即关闭。</p>
                <form method="post" action="/submit">
                  <input type="hidden" name="k" value="${escapeHtml(token)}">
                  <label for="quick_input">一键粘贴配对串（可选，来自 print-watch-config.sh）</label>
                  <textarea id="quick_input" name="quick_input" placeholder="spotfurry-soloist://pair?url=https%3A%2F%2F...&token=... 或 JSON"></textarea>
                  <div class="divider">—— 或手动填写 ——</div>
                  <label for="base_url">服务器域名 (https://...)</label>
                  <input id="base_url" name="base_url" type="text" inputmode="url" autocomplete="off" autocapitalize="off" spellcheck="false" placeholder="https://soloist.example.com">
                  <label for="token">Bridge Token</label>
                  <input id="token" name="token" type="password" autocomplete="off" autocapitalize="off" spellcheck="false" placeholder="服务器 .env 中的 BRIDGE_TOKEN">
                  <button type="submit">校验并保存到手表</button>
                </form>
                <p class="note">公网域名强制 HTTPS；局域网内网 IP 允许 HTTP。请勿将 Bridge Token 分享给他人。</p>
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
              <style>body{font-family:system-ui,sans-serif;background:#0b0b0c;color:#f3f4f6;padding:24px}.card{max-width:480px;margin:0 auto;background:#18181b;border-radius:16px;padding:20px;border:1px solid #1ed760}h1{color:#1ed760;font-size:20px;margin:0 0 10px}</style>
            </head>
            <body>
              <div class="card">
                <h1>云端 Soloist 配对成功</h1>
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
              <style>body{font-family:system-ui,sans-serif;background:#0b0b0c;color:#f3f4f6;padding:24px}.card{max-width:480px;margin:0 auto;background:#18181b;border-radius:16px;padding:20px;border:1px solid #ef4444}h1{color:#f87171;font-size:20px;margin:0 0 10px}a{display:inline-block;margin-top:12px;color:#1ed760}</style>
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

private data class ParsedSoloistHttpRequest(
    val method: String,
    val target: String,
    val body: ByteArray
)

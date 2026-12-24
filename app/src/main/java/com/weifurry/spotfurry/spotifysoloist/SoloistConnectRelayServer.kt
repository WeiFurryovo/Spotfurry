package com.weifurry.spotfurry.spotifysoloist

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.net.URI
import java.net.URLDecoder
import java.util.concurrent.atomic.AtomicBoolean

internal data class ZeroConfRelayEndpoint(
    val host: String,
    val port: Int,
    val serviceName: String,
    val isLoopbackOnly: Boolean
)

internal fun interface ZeroConfForwarder {
    fun forward(
        method: String,
        rawQuery: String,
        contentType: String?,
        body: ByteArray?
    ): SoloistRawHttpReply
}

internal interface ZeroConfNsdRegistrar {
    fun register(serviceName: String, port: Int, onResult: (Result<String>) -> Unit)
    fun unregister()
}

/**
 * Android `NsdManager` + `WifiManager.MulticastLock` registrar for advertising
 * `_spotify-connect._tcp` over the local Wi-Fi or phone hotspot during cloud Soloist pairing.
 *
 * Acquiring `MulticastLock` is essential on Wear OS so the Wi-Fi chip does not drop incoming
 * mDNS queries (`224.0.0.251:5353`) from the user's phone.
 */
internal class AndroidZeroConfNsdRegistrar(context: Context) : ZeroConfNsdRegistrar {
    private val appContext = context.applicationContext
    private val stateLock = Any()
    private var multicastLock: WifiManager.MulticastLock? = null
    private var activeListener: NsdManager.RegistrationListener? = null
    private var registered: Boolean = false
    private var unregisterRequested: Boolean = false

    override fun register(serviceName: String, port: Int, onResult: (Result<String>) -> Unit) {
        unregister()

        val cleanName = SoloistConnectRelayServer.sanitizeZeroConfServiceName(serviceName)
        val nsdManager = appContext.getSystemService(NsdManager::class.java)
        if (nsdManager == null) {
            onResult(Result.failure(IllegalStateException("当前系统不支持 NsdManager 局域网广播")))
            return
        }

        val wifiManager = appContext.getSystemService(WifiManager::class.java)
        val lock =
            runCatching {
                wifiManager?.createMulticastLock(MULTICAST_LOCK_TAG)?.apply {
                    setReferenceCounted(false)
                    acquire()
                }
            }.getOrNull()

        val listenPort = port
        val serviceInfo = NsdServiceInfo()
        serviceInfo.serviceName = cleanName
        serviceInfo.serviceType = SPOTIFY_CONNECT_SERVICE_TYPE
        serviceInfo.port = listenPort
        serviceInfo.setAttribute("CPath", ZC_PATH)
        serviceInfo.setAttribute("VERSION", ZC_PROTOCOL_VERSION)
        serviceInfo.setAttribute("Stack", ZC_STACK)

        val listener =
            object : NsdManager.RegistrationListener {
                override fun onServiceRegistered(info: NsdServiceInfo) {
                    val shouldUnregisterNow: Boolean
                    synchronized(stateLock) {
                        if (activeListener !== this) {
                            shouldUnregisterNow = true
                        } else if (unregisterRequested) {
                            activeListener = null
                            registered = false
                            shouldUnregisterNow = true
                        } else {
                            registered = true
                            shouldUnregisterNow = false
                        }
                    }
                    if (shouldUnregisterNow) {
                        runCatching { nsdManager.unregisterService(this) }
                        return
                    }
                    val resolvedName = info.serviceName?.takeIf { it.isNotBlank() } ?: cleanName
                    onResult(Result.success(resolvedName))
                }

                override fun onRegistrationFailed(info: NsdServiceInfo, errorCode: Int) {
                    val wasActive: Boolean
                    synchronized(stateLock) {
                        wasActive = activeListener === this
                        if (wasActive) {
                            activeListener = null
                            registered = false
                        }
                    }
                    if (wasActive) {
                        releaseMulticastLock()
                        onResult(
                            Result.failure(
                                IllegalStateException("mDNS 广播注册失败（错误码 $errorCode）")
                            )
                        )
                    }
                }

                override fun onServiceUnregistered(info: NsdServiceInfo) {
                    synchronized(stateLock) {
                        if (activeListener === this) {
                            activeListener = null
                            registered = false
                        }
                    }
                }

                override fun onUnregistrationFailed(info: NsdServiceInfo, errorCode: Int) {
                    synchronized(stateLock) {
                        if (activeListener === this) {
                            activeListener = null
                            registered = false
                        }
                    }
                }
            }

        synchronized(stateLock) {
            unregisterRequested = false
            registered = false
            multicastLock = lock
            activeListener = listener
        }

        try {
            nsdManager.registerService(serviceInfo, NsdManager.PROTOCOL_DNS_SD, listener)
        } catch (e: Exception) {
            synchronized(stateLock) {
                if (activeListener === listener) {
                    activeListener = null
                    registered = false
                }
            }
            releaseMulticastLock()
            onResult(Result.failure(IllegalStateException("无法启动 mDNS 广播：${e.message ?: "未知错误"}", e)))
        }
    }

    override fun unregister() {
        val listenerToUnregister: NsdManager.RegistrationListener?
        synchronized(stateLock) {
            unregisterRequested = true
            if (registered && activeListener != null) {
                listenerToUnregister = activeListener
                activeListener = null
                registered = false
            } else {
                listenerToUnregister = null
            }
        }
        if (listenerToUnregister != null) {
            val nsdManager = appContext.getSystemService(NsdManager::class.java)
            runCatching { nsdManager?.unregisterService(listenerToUnregister) }
        }
        releaseMulticastLock()
    }

    private fun releaseMulticastLock() {
        val lockToRelease =
            synchronized(stateLock) {
                val current = multicastLock
                multicastLock = null
                current
            }
        if (lockToRelease != null) {
            runCatching {
                if (lockToRelease.isHeld) {
                    lockToRelease.release()
                }
            }
        }
    }

    private companion object {
        const val MULTICAST_LOCK_TAG = "spotfurry-soloist-zc"
        const val SPOTIFY_CONNECT_SERVICE_TYPE = "_spotify-connect._tcp"
        const val ZC_PATH = "/zc"
        const val ZC_PROTOCOL_VERSION = "1.0"
        const val ZC_STACK = "SP"
    }
}

/**
 * Ephemeral on-watch HTTP + mDNS ZeroConf pairing relay for cloud Spotify Soloist servers.
 *
 * Advertises `_spotify-connect._tcp` (`CPath=/zc`) on the phone hotspot or local Wi-Fi and
 * transparently forwards `GET /zc?...` (`getInfo`) and `POST /zc` (`addUser`, supporting both
 * `Content-Length` and `Transfer-Encoding: chunked`) over authenticated HTTPS to `/api/zc`
 * via [forwarder]. Never logs credentials or POST body payloads.
 */
internal class SoloistConnectRelayServer(
    private val serviceName: String,
    private val forwarder: ZeroConfForwarder,
    private val bindAddress: InetAddress? = null,
    private val nsdRegistrar: ZeroConfNsdRegistrar? = null,
    private val onActivity: (String) -> Unit = {}
) : Closeable {
    private val running = AtomicBoolean(false)
    private val nsdStarted = AtomicBoolean(false)
    private var serverSocket: ServerSocket? = null
    private var acceptThread: Thread? = null

    fun start(): ZeroConfRelayEndpoint {
        check(running.compareAndSet(false, true)) { "Soloist Connect relay server is already running" }
        val cleanName = sanitizeZeroConfServiceName(serviceName)
        val socket =
            try {
                if (bindAddress != null) {
                    ServerSocket(0, 16, bindAddress)
                } else {
                    ServerSocket(0, 16)
                }
            } catch (e: Exception) {
                running.set(false)
                throw e
            }
        serverSocket = socket
        val port = socket.localPort
        val lanIp = if (bindAddress == null) findPreferredRelayIpv4() else null
        val displayHost =
            when {
                bindAddress != null -> bindAddress.hostAddress ?: "127.0.0.1"
                lanIp != null -> lanIp
                else -> "127.0.0.1"
            }
        val isLoopbackOnly = displayHost == "127.0.0.1"

        val worker =
            Thread(
                { acceptLoop(socket) },
                "spotfurry-soloist-zc-accept"
            ).apply {
                isDaemon = true
                start()
            }
        acceptThread = worker

        if (nsdRegistrar != null) {
            nsdStarted.set(true)
            nsdRegistrar.register(cleanName, port) { result ->
                if (!running.get()) return@register
                result
                    .onSuccess { resolvedName ->
                        emitActivity("正在广播「$resolvedName」，请在手机 Spotify 选择此设备")
                    }
                    .onFailure { err ->
                        emitActivity(err.message ?: "mDNS 广播注册失败，请确认手表已连接 Wi-Fi 或热点")
                    }
            }
        }

        return ZeroConfRelayEndpoint(
            host = displayHost,
            port = port,
            serviceName = cleanName,
            isLoopbackOnly = isLoopbackOnly
        )
    }

    /** For callers that must observe completed shutdown off the UI thread, before reusing the port. */
    internal fun closeAndAwaitListener(timeoutMs: Long): Boolean {
        require(timeoutMs > 0)
        val listener = acceptThread
        close()
        if (listener == null) return true
        listener.join(timeoutMs)
        return !listener.isAlive
    }

    override fun close() {
        val wasRunning = running.getAndSet(false)
        val socketToClose = serverSocket
        serverSocket = null
        acceptThread = null
        runCatching { socketToClose?.close() }
        val shouldUnregister = nsdStarted.getAndSet(false)
        if (wasRunning || shouldUnregister) {
            runCatching { nsdRegistrar?.unregister() }
        }
    }

    private fun acceptLoop(server: ServerSocket) {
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
                    { handleClient(client) },
                    "spotfurry-soloist-zc-conn"
                )
            handler.isDaemon = true
            handler.start()
        }
    }

    private fun handleClient(socket: Socket) {
        socket.use { conn ->
            conn.soTimeout = SOCKET_TIMEOUT_MS
            val input = BufferedInputStream(conn.getInputStream())
            val parsed =
                when (val result = readHttpRequest(input, conn)) {
                    is HttpReadOutcome.Empty -> return
                    is HttpReadOutcome.Error -> {
                        writeJsonError(conn, result.status, result.statusString)
                        return
                    }
                    is HttpReadOutcome.Ok -> result.request
                }

            val (path, rawQuery) = splitTargetPathAndQuery(parsed.target)
            if (path != "/zc" && path != "/zc/") {
                writeJsonError(conn, 404, "NOT_FOUND")
                return
            }
            if (parsed.method != "GET" && parsed.method != "POST") {
                writeJsonError(conn, 405, "METHOD_NOT_ALLOWED")
                return
            }

            val actionLabel = extractSafeAction(parsed.method, rawQuery, parsed.contentType, parsed.body)
            if (parsed.method == "GET") {
                emitActivity("收到手机查询 ($actionLabel)")
            } else {
                emitActivity("收到手机配对请求 ($actionLabel)，正在转发至云端…")
            }

            val reply =
                try {
                    forwarder.forward(
                        method = parsed.method,
                        rawQuery = rawQuery,
                        contentType = if (parsed.method == "POST") parsed.contentType else null,
                        body = if (parsed.method == "POST") parsed.body else null
                    )
                } catch (e: Exception) {
                    val detail = e.message?.take(80)?.takeIf { it.isNotBlank() } ?: "网络连接异常"
                    emitActivity("转发到云端失败：$detail")
                    writeJsonError(conn, 502, "BRIDGE_RELAY_ERROR")
                    return
                }

            writeHttpResponse(
                socket = conn,
                status = reply.status,
                contentType = reply.contentType,
                body = reply.body
            )

            when {
                reply.status == 409 ->
                    emitActivity("云端已完成配对，临时配对通道已自动关闭")
                parsed.method == "POST" && reply.status in 200..299 ->
                    if (actionLabel == "addUser") {
                        emitActivity("已转发配对凭证 (addUser)，等待云端确认…")
                    } else {
                        emitActivity("已转发手机请求 ($actionLabel)，等待云端确认…")
                    }
                reply.status !in 200..299 ->
                    emitActivity("云端返回异常状态 (HTTP ${reply.status})")
            }
        }
    }

    private fun readHttpRequest(input: BufferedInputStream, conn: Socket): HttpReadOutcome {
        val headerBytes = ByteArrayOutputStream()
        var matched = 0
        while (true) {
            val b = input.read()
            if (b == -1) {
                return if (headerBytes.size() == 0) {
                    HttpReadOutcome.Empty
                } else {
                    HttpReadOutcome.Error(400, "BAD_REQUEST")
                }
            }
            if (headerBytes.size() >= MAX_HEADER_BYTES) {
                return HttpReadOutcome.Error(431, "HEADER_TOO_LARGE")
            }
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

        val headerText = headerBytes.toString(Charsets.ISO_8859_1.name())
        val lines = headerText.split("\r\n")
        val requestLine = lines.firstOrNull()?.split(' ')?.filter { it.isNotEmpty() } ?: return HttpReadOutcome.Error(400, "BAD_REQUEST")
        if (requestLine.size < 2) return HttpReadOutcome.Error(400, "BAD_REQUEST")
        val method = requestLine[0].uppercase()
        val target = requestLine[1]

        val headers = mutableMapOf<String, String>()
        for (i in 1 until lines.size) {
            val line = lines[i]
            if (line.isEmpty()) break
            val idx = line.indexOf(':')
            if (idx <= 0) continue
            val name = line.substring(0, idx).trim().lowercase()
            val value = line.substring(idx + 1).trim()
            val existing = headers[name]
            headers[name] = if (existing == null) value else "$existing, $value"
        }

        val expectHeader = headers["expect"].orEmpty()
        if (expectHeader.contains("100-continue", ignoreCase = true)) {
            runCatching {
                val out = conn.getOutputStream()
                out.write("HTTP/1.1 100 Continue\r\n\r\n".toByteArray(Charsets.ISO_8859_1))
                out.flush()
            }
        }

        val transferEncoding = headers["transfer-encoding"].orEmpty()
        val isChunked =
            transferEncoding
                .split(',')
                .any { it.trim().equals("chunked", ignoreCase = true) }

        val body: ByteArray? =
            when {
                isChunked -> {
                    when (val chunkOutcome = readChunkedBody(input)) {
                        is BodyReadOutcome.Ok -> chunkOutcome.bytes
                        is BodyReadOutcome.Error ->
                            return HttpReadOutcome.Error(chunkOutcome.status, chunkOutcome.statusString)
                    }
                }
                headers.containsKey("content-length") -> {
                    val contentLength =
                        headers["content-length"]
                            ?.substringBefore(',')
                            ?.trim()
                            ?.toLongOrNull()
                            ?: return HttpReadOutcome.Error(400, "INVALID_CONTENT_LENGTH")
                    if (contentLength < 0L) {
                        return HttpReadOutcome.Error(400, "INVALID_CONTENT_LENGTH")
                    }
                    if (contentLength > MAX_BODY_BYTES) {
                        return HttpReadOutcome.Error(413, "PAYLOAD_TOO_LARGE")
                    }
                    val expected = contentLength.toInt()
                    val buf = ByteArray(expected)
                    var offset = 0
                    while (offset < expected) {
                        val read = input.read(buf, offset, expected - offset)
                        if (read <= 0) {
                            return HttpReadOutcome.Error(400, "INCOMPLETE_BODY")
                        }
                        offset += read
                    }
                    buf
                }
                method == "POST" -> ByteArray(0)
                else -> null
            }

        return HttpReadOutcome.Ok(
            ParsedZeroConfRequest(
                method = method,
                target = target,
                contentType = headers["content-type"],
                body = body
            )
        )
    }

    private fun readChunkedBody(input: BufferedInputStream): BodyReadOutcome {
        val out = ByteArrayOutputStream()
        while (true) {
            val sizeLine = readLineCrlf(input, MAX_CHUNK_LINE_BYTES)
                ?: return BodyReadOutcome.Error(400, "BAD_CHUNK_HEADER")
            val sizeToken = sizeLine.substringBefore(';').trim()
            if (sizeToken.isEmpty() || !sizeToken.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) {
                return BodyReadOutcome.Error(400, "BAD_CHUNK_SIZE")
            }
            val normalizedHex = sizeToken.trimStart('0').ifEmpty { "0" }
            if (normalizedHex == "0") {
                // Consume optional trailer headers until the terminating blank line.
                var trailerBytes = 0
                while (true) {
                    val trailerLine = readLineCrlf(input, MAX_CHUNK_LINE_BYTES)
                        ?: return BodyReadOutcome.Error(400, "BAD_CHUNK_TRAILER")
                    if (trailerLine.isEmpty()) break
                    trailerBytes += trailerLine.length + 2
                    if (trailerBytes > MAX_TRAILER_BYTES) {
                        return BodyReadOutcome.Error(431, "TRAILER_TOO_LARGE")
                    }
                }
                return BodyReadOutcome.Ok(out.toByteArray())
            }
            if (normalizedHex.length > 8) {
                return BodyReadOutcome.Error(413, "PAYLOAD_TOO_LARGE")
            }
            val chunkSizeLong = normalizedHex.toLong(16)
            val remainingCapacity = (MAX_BODY_BYTES - out.size()).toLong()
            if (chunkSizeLong > remainingCapacity) {
                return BodyReadOutcome.Error(413, "PAYLOAD_TOO_LARGE")
            }
            val chunkSize = chunkSizeLong.toInt()
            var remaining = chunkSize
            val buf = ByteArray(minOf(chunkSize, 4096))
            while (remaining > 0) {
                val read = input.read(buf, 0, minOf(buf.size, remaining))
                if (read <= 0) {
                    return BodyReadOutcome.Error(400, "INCOMPLETE_CHUNK")
                }
                out.write(buf, 0, read)
                remaining -= read
            }
            val firstTerm = input.read()
            if (firstTerm == '\r'.code) {
                val secondTerm = input.read()
                if (secondTerm != '\n'.code) {
                    return BodyReadOutcome.Error(400, "BAD_CHUNK_TERMINATOR")
                }
            } else if (firstTerm != '\n'.code) {
                return BodyReadOutcome.Error(400, "BAD_CHUNK_TERMINATOR")
            }
        }
    }

    private fun readLineCrlf(input: BufferedInputStream, maxLen: Int): String? {
        val line = ByteArrayOutputStream()
        while (line.size() <= maxLen) {
            val b = input.read()
            if (b == -1) return null
            if (b == '\n'.code) {
                val bytes = line.toByteArray()
                val effectiveLen =
                    if (bytes.isNotEmpty() && bytes.last() == '\r'.code.toByte()) {
                        bytes.size - 1
                    } else {
                        bytes.size
                    }
                return String(bytes, 0, effectiveLen, Charsets.ISO_8859_1)
            }
            line.write(b)
        }
        return null
    }

    private fun writeJsonError(socket: Socket, status: Int, statusString: String) {
        val body = """{"status":$status,"statusString":"$statusString"}""".toByteArray(Charsets.UTF_8)
        writeHttpResponse(
            socket = socket,
            status = status,
            contentType = "application/json",
            body = body
        )
    }

    private fun writeHttpResponse(
        socket: Socket,
        status: Int,
        contentType: String,
        body: ByteArray
    ) {
        val cleanContentType =
            contentType
                .replace("\r", "")
                .replace("\n", "")
                .trim()
                .ifEmpty { "application/json" }
        val reason = httpReasonPhrase(status)
        val headers =
            buildString {
                append("HTTP/1.1 ").append(status).append(' ').append(reason).append("\r\n")
                append("Content-Type: ").append(cleanContentType).append("\r\n")
                append("Content-Length: ").append(body.size).append("\r\n")
                append("Cache-Control: no-store\r\n")
                append("Connection: close\r\n\r\n")
            }.toByteArray(Charsets.ISO_8859_1)
        val out = socket.getOutputStream()
        out.write(headers)
        if (body.isNotEmpty()) {
            out.write(body)
        }
        out.flush()
    }

    private fun emitActivity(message: String) {
        runCatching { onActivity(message) }
    }

    companion object {
        internal const val DEFAULT_SERVICE_NAME = "Spotfurry Cloud"
        internal const val MAX_BODY_BYTES = 64 * 1024
        private const val MAX_SERVICE_NAME_UTF8_BYTES = 63
        private const val SOCKET_TIMEOUT_MS = 10_000
        private const val MAX_HEADER_BYTES = 16 * 1024
        private const val MAX_CHUNK_LINE_BYTES = 4 * 1024
        private const val MAX_TRAILER_BYTES = 8 * 1024
        private val SAFE_ACTION_REGEX = Regex("^[A-Za-z0-9_-]{1,24}$")

        internal fun sanitizeZeroConfServiceName(raw: String): String {
            val cleaned =
                raw
                    .filter { it.code >= 0x20 && it.code != 0x7F }
                    .trim()
                    .ifEmpty { DEFAULT_SERVICE_NAME }
            if (cleaned.toByteArray(Charsets.UTF_8).size <= MAX_SERVICE_NAME_UTF8_BYTES) {
                return cleaned
            }
            val builder = StringBuilder()
            var byteCount = 0
            var index = 0
            while (index < cleaned.length) {
                val cp = cleaned.codePointAt(index)
                val charCount = Character.charCount(cp)
                val piece = cleaned.substring(index, index + charCount)
                val pieceBytes = piece.toByteArray(Charsets.UTF_8).size
                if (byteCount + pieceBytes > MAX_SERVICE_NAME_UTF8_BYTES) break
                builder.append(piece)
                byteCount += pieceBytes
                index += charCount
            }
            return builder.toString().trim().ifEmpty { DEFAULT_SERVICE_NAME }
        }

        /**
         * Finds a reachable LAN IPv4 address for hotspot/Wi-Fi ZeroConf relay display.
         * Supports `192.168.x`, `172.16-31.x` (iPhone/Samsung hotspots), and `10.x`,
         * prioritizing Wi-Fi interfaces before falling back to [SoloistLanPairingServer.findPreferredLanIpv4].
         */
        internal fun findPreferredRelayIpv4(): String? {
            val wifiCandidates = mutableListOf<String>()
            val otherCandidates = mutableListOf<String>()
            runCatching {
                val ifaces = NetworkInterface.getNetworkInterfaces() ?: return@runCatching
                while (ifaces.hasMoreElements()) {
                    val iface = ifaces.nextElement()
                    if (!iface.isUp || iface.isLoopback || iface.isVirtual) continue
                    val name = iface.name.orEmpty().lowercase()
                    val isWifiLike =
                        name.startsWith("wlan") ||
                            name.startsWith("wifi") ||
                            name.startsWith("ap") ||
                            name.startsWith("swlan")
                    val addrs = iface.inetAddresses
                    while (addrs.hasMoreElements()) {
                        val addr = addrs.nextElement()
                        if (addr is Inet4Address && !addr.isLoopbackAddress && addr.isSiteLocalAddress) {
                            val host = addr.hostAddress ?: continue
                            if (isWifiLike) {
                                wifiCandidates += host
                            } else {
                                otherCandidates += host
                            }
                        }
                    }
                }
            }
            return pickPreferredSiteLocal(wifiCandidates)
                ?: pickPreferredSiteLocal(otherCandidates)
                ?: SoloistLanPairingServer.findPreferredLanIpv4()
        }

        private fun pickPreferredSiteLocal(candidates: List<String>): String? =
            candidates.firstOrNull { it.startsWith("192.168.") }
                ?: candidates.firstOrNull { is172Private(it) }
                ?: candidates.firstOrNull { it.startsWith("10.") }
                ?: candidates.firstOrNull()

        private fun is172Private(ip: String): Boolean {
            if (!ip.startsWith("172.")) return false
            val secondOctet = ip.substringAfter("172.").substringBefore('.').toIntOrNull() ?: return false
            return secondOctet in 16..31
        }

        private fun splitTargetPathAndQuery(target: String): Pair<String, String> {
            val normalized =
                if (target.startsWith("http://", ignoreCase = true) ||
                    target.startsWith("https://", ignoreCase = true)
                ) {
                    runCatching {
                        val uri = URI(target)
                        val p = uri.rawPath.orEmpty().ifEmpty { "/" }
                        val q = uri.rawQuery.orEmpty()
                        if (q.isNotEmpty()) "$p?$q" else p
                    }.getOrDefault(target)
                } else {
                    target
                }
            val path = normalized.substringBefore('?')
            val query = normalized.substringAfter('?', "")
            return path to query
        }

        private fun extractSafeAction(
            method: String,
            rawQuery: String,
            contentType: String?,
            body: ByteArray?
        ): String {
            findSafeActionParam(rawQuery)?.let { return it }
            if (method == "POST" && body != null && body.isNotEmpty()) {
                val isForm =
                    contentType.isNullOrBlank() ||
                        contentType.contains("application/x-www-form-urlencoded", ignoreCase = true)
                if (isForm) {
                    findSafeActionParam(body.toString(Charsets.UTF_8))?.let { return it }
                }
            }
            return if (method == "GET") "getInfo" else "addUser"
        }

        private fun findSafeActionParam(encoded: String): String? {
            if (encoded.isBlank()) return null
            for (pair in encoded.split('&')) {
                val eq = pair.indexOf('=')
                if (eq <= 0) continue
                val key = pair.substring(0, eq)
                if (!key.equals("action", ignoreCase = true)) continue
                val rawValue = pair.substring(eq + 1)
                val decoded = runCatching { URLDecoder.decode(rawValue, "UTF-8") }.getOrNull()?.trim()
                    ?: continue
                if (SAFE_ACTION_REGEX.matches(decoded)) {
                    return decoded
                }
            }
            return null
        }

        private fun httpReasonPhrase(status: Int): String =
            when (status) {
                200 -> "OK"
                204 -> "No Content"
                400 -> "Bad Request"
                401 -> "Unauthorized"
                403 -> "Forbidden"
                404 -> "Not Found"
                405 -> "Method Not Allowed"
                409 -> "Conflict"
                413 -> "Payload Too Large"
                431 -> "Request Header Fields Too Large"
                500 -> "Internal Server Error"
                502 -> "Bad Gateway"
                503 -> "Service Unavailable"
                else -> "Status"
            }
    }
}

private data class ParsedZeroConfRequest(
    val method: String,
    val target: String,
    val contentType: String?,
    val body: ByteArray?
)

private sealed interface HttpReadOutcome {
    data object Empty : HttpReadOutcome
    data class Ok(val request: ParsedZeroConfRequest) : HttpReadOutcome
    data class Error(val status: Int, val statusString: String) : HttpReadOutcome
}

private sealed interface BodyReadOutcome {
    data class Ok(val bytes: ByteArray) : BodyReadOutcome
    data class Error(val status: Int, val statusString: String) : BodyReadOutcome
}

package com.weifurry.spotfurry.stream

import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.net.CookieHandler
import java.net.URI
import javax.net.ssl.HttpsURLConnection

internal enum class StreamIssue(val label: String) {
    ADDRESS("媒体地址无效或分段跨域"), REDIRECT("来源要求跳转，请提供直达地址"),
    DENIED("媒体服务拒绝访问"), MISSING("清单或分段不存在"), LIMITED("请求受限，请稍后再试"),
    RANGE("分段范围不匹配"), NETWORK("媒体连接失败"), TIMEOUT("连接或读取超时"),
    TLS("安全连接失败"), MANIFEST("清单内容或格式不支持"), DECODER("无法解码此音轨"),
    AUDIO("没有可用的音频轨道"), NO_OUTPUT("未检测到音频输出推进"),
    PROTECTED("需要匹配的 Widevine 音轨与授权"), LICENSE("未获得内容许可"),
    PROVISION("设备未预配，请先测试系统会话"), LIVE("已离开直播窗口，请重新播放"), OTHER("播放失败")
}

internal class StreamFailure(val issue: StreamIssue) : IOException(issue.name)

/** One Media3 GET, including byte-range HLS playlists and DASH SegmentBase reads. */
internal class StreamTransport(
    private val source: OnlineInput,
    private val connect: (URI) -> HttpsURLConnection = { it.toURL().openConnection() as HttpsURLConnection },
    private val hasCookies: () -> Boolean = { CookieHandler.getDefault() != null }
) : Closeable {
    private var connection: HttpsURLConnection? = null
    private var stream: InputStream? = null
    private var remaining = -1L
    private var total = 0L
    private var limit = Long.MAX_VALUE

    fun open(address: String, offset: Long, length: Long): Long {
        if (address.length !in 1..4096) throw StreamFailure(StreamIssue.ADDRESS)
        val target = runCatching { URI(address) }.getOrNull() ?: throw StreamFailure(StreamIssue.ADDRESS)
        if (!source.permits(target) || hasCookies()) throw StreamFailure(StreamIssue.ADDRESS)
        if (offset < 0 || length < -1 || length == 0L || length > Long.MAX_VALUE - offset) {
            throw StreamFailure(StreamIssue.RANGE)
        }
        val ranged = offset > 0 || length > 0
        val path = target.path.lowercase()
        limit = if (path.endsWith(".mpd") || path.endsWith(".m3u8")) 1024L * 1024 else Long.MAX_VALUE
        total = 0
        val http = connect(target)
        connection = http
        try {
            http.instanceFollowRedirects = false
            http.useCaches = false
            http.connectTimeout = 8_000
            http.readTimeout = 10_000
            http.setRequestProperty("Accept-Encoding", "identity")
            http.setRequestProperty("Cache-Control", "no-store")
            if (ranged) {
                val end = if (length < 0) "" else (offset + length - 1).toString()
                http.setRequestProperty("Range", "bytes=$offset-$end")
            }
            val code = http.responseCode
            val size = http.contentLengthLong
            when (code) {
                200 -> if (offset != 0L) throw StreamFailure(StreamIssue.RANGE)
                206 -> {
                    val header = http.getHeaderField("Content-Range").orEmpty()
                    val start = header.removePrefix("bytes ").substringBefore('-').toLongOrNull()
                    val end = header.substringAfter('-').substringBefore('/').toLongOrNull()
                    if (!header.startsWith("bytes ") || start != offset || end == null || end < offset ||
                        (length > 0 && end != offset + length - 1) || (size >= 0 && size != end - offset + 1)
                    ) throw StreamFailure(StreamIssue.RANGE)
                }
                in 300..399 -> throw StreamFailure(StreamIssue.REDIRECT)
                401, 403 -> throw StreamFailure(StreamIssue.DENIED)
                404, 410 -> throw StreamFailure(StreamIssue.MISSING)
                416 -> throw StreamFailure(StreamIssue.RANGE)
                429 -> throw StreamFailure(StreamIssue.LIMITED)
                else -> throw StreamFailure(StreamIssue.NETWORK)
            }
            if (size >= 0 && length > size) throw StreamFailure(StreamIssue.RANGE)
            remaining = if (length >= 0) length else size
            if (remaining > limit || http.contentType?.startsWith("text/html", true) == true) {
                throw StreamFailure(StreamIssue.MANIFEST)
            }
            stream = http.inputStream
            return remaining
        } catch (e: Exception) {
            close()
            throw e
        }
    }

    fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (remaining == 0L) return -1
        val input = stream ?: throw StreamFailure(StreamIssue.NETWORK)
        val max = if (remaining < 0) length else minOf(length.toLong(), remaining).toInt()
        val n = input.read(buffer, offset, max)
        if (n < 0 && remaining > 0) throw StreamFailure(StreamIssue.RANGE)
        if (n > 0) {
            total += n
            if (total > limit) throw StreamFailure(StreamIssue.MANIFEST)
            if (remaining > 0) remaining -= n
        }
        return n
    }

    override fun close() {
        try { stream?.close() } finally {
            stream = null
            connection?.disconnect()
            connection = null
        }
    }
}

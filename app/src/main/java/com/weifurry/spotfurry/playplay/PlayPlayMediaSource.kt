package com.weifurry.spotfurry.playplay

import android.content.Context
import android.net.Uri
import android.os.Handler
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import com.weifurry.spotfurry.stream.SessionMediaSource
import com.weifurry.spotfurry.widevine.WidevineStartGate
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response

internal data class PlayPlayTrackRequest(
    val trackId: String,
    val title: String,
    val artist: String
)

/**
 * Streaming AES-128-CTR decrypting Media3 DataSource for Spotify PlayPlay v5 Ogg Vorbis audio.
 *
 * - Logical stream position 0 maps to encrypted file offset `0xA7` (167 bytes) so ExoPlayer sees
 *   a standard `OggS` Vorbis stream without buffering the entire song in watch RAM.
 * - On initial open at position 0, reads the leading `0xA7` private Spotify header to extract
 *   embedded ReplayGain loudness data (`PlayPlayNormalization`) at zero extra network round-trips.
 * - Uses shared OkHttp connection pooling and automatically fails over across all `storage-resolve`
 *   CDN mirrors on open or mid-stream network drops via exact HTTP Range resumption.
 */
@OptIn(UnstableApi::class)
internal class PlayPlayOggDataSource(
    private val request: PlayPlayTrackRequest,
    private val client: PlayPlayDesktopClient,
    private val resolvedCache: AtomicReference<PlayPlayResolvedTrack?>,
    private val normalizationCache: AtomicReference<PlayPlayNormalization?> = AtomicReference(null),
    private val onNormalization: (PlayPlayNormalization) -> Unit = {},
    private val crypto: PlayPlayCryptoBridge = PlayPlayNative,
    private val httpClient: OkHttpClient = client.cdnHttpClient()
) : BaseDataSource(/* isNetwork= */ true) {
    private var currentUri: Uri? = null
    private var response: Response? = null
    private var inputStream: InputStream? = null
    private var resolvedTrack: PlayPlayResolvedTrack? = null
    private var activeCdnIndex: Int = 0
    private var failoverCount: Int = 0
    private var rawFileOffset: Long = PlayPlayConstants.OGG_HEADER_SIZE.toLong()
    private var remainingBytes: Long = C.LENGTH_UNSET.toLong()
    private var requestedRangeEnd: Long? = null
    private var checkedMagic: Boolean = false
    private var readScratch: ByteArray = ByteArray(0)

    override fun getUri(): Uri? = currentUri

    override fun open(dataSpec: DataSpec): Long {
        if (dataSpec.position < 0L) throw IOException("Negative position")
        transferInitializing(dataSpec)
        val result = openRange(dataSpec.position, dataSpec.length)
        currentUri = dataSpec.uri
        transferStarted(dataSpec)
        return result
    }

    internal fun openRange(position: Long, length: Long = C.LENGTH_UNSET.toLong()): Long {
        if (position < 0L) throw IOException("Negative position")

        val resolved = resolvedCache.get() ?: runBlocking {
            client.resolveTrack(request.trackId)
        }.also { resolvedCache.compareAndSet(null, it) }

        resolvedTrack = resolved
        activeCdnIndex = 0
        failoverCount = 0

        val headerSize = PlayPlayConstants.OGG_HEADER_SIZE.toLong()
        val logicalStart = headerSize + position
        val needHeader = position == 0L && normalizationCache.get() == null
        val fetchStart = if (needHeader) 0L else logicalStart
        requestedRangeEnd = if (length != C.LENGTH_UNSET.toLong()) {
            logicalStart + length - 1L
        } else {
            null
        }
        rawFileOffset = logicalStart
        checkedMagic = position != 0L

        val opened = openWithFailover(resolved, fetchStart, requestedRangeEnd)
        val resp = opened.response
        val stream = opened.stream
        val status = resp.code

        val contentLength = resp.body?.contentLength() ?: -1L
        if (needHeader) {
            if (status == HttpURLConnection.HTTP_OK || status == HttpURLConnection.HTTP_PARTIAL) {
                readAndParsePrivateHeader(stream, resolved.audioKey)
            }
        } else if (status == HttpURLConnection.HTTP_OK && fetchStart > 0L) {
            // Server ignored Range: skip to logicalStart before decrypting.
            skipFully(stream, fetchStart)
        }

        response = resp
        inputStream = stream

        val skippedHeaderBytes = if (needHeader) headerSize else 0L
        remainingBytes = when {
            length != C.LENGTH_UNSET.toLong() -> length
            status == HttpURLConnection.HTTP_PARTIAL && contentLength > skippedHeaderBytes ->
                contentLength - skippedHeaderBytes
            status == HttpURLConnection.HTTP_OK && contentLength > logicalStart ->
                contentLength - logicalStart
            else -> C.LENGTH_UNSET.toLong()
        }
        return remainingBytes
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (remainingBytes == 0L) return C.RESULT_END_OF_INPUT
        val resolved = resolvedTrack ?: return C.RESULT_END_OF_INPUT

        val toRead = if (remainingBytes != C.LENGTH_UNSET.toLong()) {
            minOf(length.toLong(), remainingBytes).toInt()
        } else {
            length
        }

        val buf = acquireScratch(toRead)
        val n = readWithFailover(resolved, buf, toRead)
        if (n < 0) return C.RESULT_END_OF_INPUT

        val chunk = if (n == buf.size) buf else buf.copyOf(n)
        val plain = crypto.decryptRange(resolved.audioKey, rawFileOffset, chunk)

        if (!checkedMagic && rawFileOffset == PlayPlayConstants.OGG_HEADER_SIZE.toLong() && plain.size >= 4) {
            checkedMagic = true
            val magicOk = plain[0] == PlayPlayConstants.OGG_MAGIC[0] &&
                plain[1] == PlayPlayConstants.OGG_MAGIC[1] &&
                plain[2] == PlayPlayConstants.OGG_MAGIC[2] &&
                plain[3] == PlayPlayConstants.OGG_MAGIC[3]
            if (!magicOk) {
                throw PlayPlayException("PlayPlay 解密校验失败：未检测到 OggS 头")
            }
        }

        System.arraycopy(plain, 0, buffer, offset, plain.size)
        rawFileOffset += plain.size.toLong()
        if (remainingBytes != C.LENGTH_UNSET.toLong()) {
            remainingBytes = (remainingBytes - plain.size.toLong()).coerceAtLeast(0L)
        }
        bytesTransferred(plain.size)
        return plain.size
    }

    override fun close() {
        closeStreamOnly()
        if (currentUri != null) {
            currentUri = null
            transferEnded()
        }
    }

    private fun closeStreamOnly() {
        try {
            inputStream?.close()
        } catch (_: IOException) {
            // Ignore close errors.
        } finally {
            inputStream = null
            try {
                response?.close()
            } catch (_: Exception) {
                // Ignore close errors.
            }
            response = null
        }
    }

    private class OpenedStream(val response: Response, val stream: InputStream)

    private fun openWithFailover(
        resolved: PlayPlayResolvedTrack,
        rawStart: Long,
        rangeEnd: Long?
    ): OpenedStream {
        val urls = resolved.cdnUrls
        var lastError: IOException? = null
        for (attempt in urls.indices) {
            val idx = (activeCdnIndex + attempt) % urls.size
            val url = urls[idx]
            try {
                val rangeHeader = if (rangeEnd != null) "bytes=$rawStart-$rangeEnd" else "bytes=$rawStart-"
                val req = Request.Builder()
                    .url(url)
                    .get()
                    .header("User-Agent", PlayPlayConstants.DESKTOP_USER_AGENT)
                    .header("Range", rangeHeader)
                    .build()
                val resp = httpClient.newCall(req).execute()
                val status = resp.code
                if (status == HttpURLConnection.HTTP_PARTIAL || status == HttpURLConnection.HTTP_OK) {
                    val body = resp.body
                    if (body != null) {
                        activeCdnIndex = idx
                        return OpenedStream(resp, body.byteStream())
                    }
                    resp.close()
                    lastError = PlayPlayException("CDN 返回空响应体")
                } else {
                    resp.close()
                    lastError = PlayPlayException("CDN 响应异常 (HTTP $status)")
                }
            } catch (e: IOException) {
                lastError = e
            }
        }
        throw lastError ?: PlayPlayException("所有 CDN 节点均不可用")
    }

    private fun readWithFailover(
        resolved: PlayPlayResolvedTrack,
        dest: ByteArray,
        toRead: Int
    ): Int {
        val maxRetries = maxOf(1, resolved.cdnUrls.size)
        while (true) {
            val stream = inputStream ?: return -1
            try {
                return stream.read(dest, 0, toRead)
            } catch (e: IOException) {
                if (failoverCount >= maxRetries || remainingBytes == 0L) throw e
                failoverCount++
                closeStreamOnly()
                activeCdnIndex = (activeCdnIndex + 1) % resolved.cdnUrls.size
                val reopened = openWithFailover(resolved, rawFileOffset, requestedRangeEnd)
                if (reopened.response.code == HttpURLConnection.HTTP_OK && rawFileOffset > 0L) {
                    skipFully(reopened.stream, rawFileOffset)
                }
                response = reopened.response
                inputStream = reopened.stream
            }
        }
    }

    private fun readAndParsePrivateHeader(stream: InputStream, audioKey: ByteArray) {
        val headerSize = PlayPlayConstants.OGG_HEADER_SIZE
        val encryptedHeader = ByteArray(headerSize)
        var readTotal = 0
        while (readTotal < headerSize) {
            val n = stream.read(encryptedHeader, readTotal, headerSize - readTotal)
            if (n < 0) throw IOException("Unexpected EOF while reading Spotify Ogg header")
            readTotal += n
        }
        val plainHeader = crypto.decryptRange(audioKey, 0L, encryptedHeader)
        PlayPlayNormalization.parse(plainHeader, PlayPlayNormalization.HEADER_OFFSET)?.let { parsed ->
            if (normalizationCache.compareAndSet(null, parsed)) {
                onNormalization(parsed)
            }
        }
    }

    private fun acquireScratch(size: Int): ByteArray {
        val target = size.coerceAtMost(MAX_SCRATCH_BYTES)
        if (readScratch.size < target) {
            readScratch = ByteArray(target)
        }
        return if (size <= readScratch.size) readScratch else ByteArray(size)
    }

    private fun skipFully(stream: InputStream, bytesToSkip: Long) {
        var remaining = bytesToSkip
        val scratch = ByteArray(4096)
        while (remaining > 0L) {
            val n = stream.read(scratch, 0, minOf(remaining, scratch.size.toLong()).toInt())
            if (n < 0) throw IOException("Unexpected EOF while skipping Spotify Ogg header")
            remaining -= n.toLong()
        }
    }

    private companion object {
        const val MAX_SCRATCH_BYTES = 32 * 1024
    }
}

@OptIn(UnstableApi::class)
internal class PlayPlayMediaSource(
    val request: PlayPlayTrackRequest,
    private val client: PlayPlayDesktopClient,
    override val mediaId: String,
    private val onNormalization: (PlayPlayMediaSource) -> Unit = {}
) : SessionMediaSource {
    override val gate = WidevineStartGate(requiresLicense = false)
    private val resolvedCache = AtomicReference<PlayPlayResolvedTrack?>(null)
    private val normalizationCache = AtomicReference<PlayPlayNormalization?>(null)

    fun normalizationFactor(): Float = normalizationCache.get()?.volumeFactor() ?: 1.0f

    override fun create(context: Context, handler: Handler, onLicensed: () -> Unit): MediaSource {
        val dataSourceFactory = DataSource.Factory {
            PlayPlayOggDataSource(
                request = request,
                client = client,
                resolvedCache = resolvedCache,
                normalizationCache = normalizationCache,
                onNormalization = { handler.post { onNormalization(this) } }
            )
        }
        val item = MediaItem.Builder()
            .setMediaId(mediaId)
            .setUri(Uri.parse("spotfurry-playplay://track/${request.trackId}"))
            .setMimeType(MimeTypes.AUDIO_OGG)
            .setMediaMetadata(
                MediaMetadata.Builder()
                    .setTitle(request.title)
                    .setArtist(request.artist)
                    .setSubtitle("Spotify · PlayPlay v5")
                    .setIsPlayable(true)
                    .build()
            )
            .build()
        return ProgressiveMediaSource.Factory(dataSourceFactory)
            .setLoadErrorHandlingPolicy(DefaultLoadErrorHandlingPolicy(1))
            .createMediaSource(item)
    }

    override fun close() {
        gate.close()
        resolvedCache.set(null)
        normalizationCache.set(null)
    }
}

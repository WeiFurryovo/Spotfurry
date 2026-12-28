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
import java.net.URL
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.runBlocking

internal data class PlayPlayTrackRequest(
    val trackId: String,
    val title: String,
    val artist: String
)

/**
 * Streaming AES-128-CTR decrypting Media3 DataSource for Spotify PlayPlay v5 Ogg Vorbis audio.
 *
 * Logical stream position 0 maps to encrypted file offset `0xA7` (167 bytes) so ExoPlayer sees
 * a standard `OggS` Vorbis stream without buffering the entire song in watch RAM.
 */
@OptIn(UnstableApi::class)
internal class PlayPlayOggDataSource(
    private val request: PlayPlayTrackRequest,
    private val client: PlayPlayDesktopClient,
    private val resolvedCache: AtomicReference<PlayPlayResolvedTrack?>,
    private val crypto: PlayPlayCryptoBridge = PlayPlayNative
) : BaseDataSource(/* isNetwork= */ true) {
    private var currentUri: Uri? = null
    private var connection: HttpURLConnection? = null
    private var inputStream: InputStream? = null
    private var audioKey: ByteArray? = null
    private var rawFileOffset: Long = PlayPlayConstants.OGG_HEADER_SIZE.toLong()
    private var remainingBytes: Long = C.LENGTH_UNSET.toLong()
    private var checkedMagic: Boolean = false

    override fun getUri(): Uri? = currentUri

    override fun open(dataSpec: DataSpec): Long {
        if (dataSpec.position < 0L) throw IOException("Negative position")
        transferInitializing(dataSpec)

        val resolved = resolvedCache.get() ?: runBlocking {
            client.resolveTrack(request.trackId)
        }.also { resolvedCache.compareAndSet(null, it) }

        audioKey = resolved.audioKey
        val headerSize = PlayPlayConstants.OGG_HEADER_SIZE.toLong()
        val rawStart = headerSize + dataSpec.position
        rawFileOffset = rawStart
        checkedMagic = dataSpec.position != 0L

        val conn = (URL(resolved.cdnUrl).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            instanceFollowRedirects = true
            connectTimeout = 15_000
            readTimeout = 20_000
            setRequestProperty("User-Agent", PlayPlayConstants.DESKTOP_USER_AGENT)
            val rangeEnd = if (dataSpec.length != C.LENGTH_UNSET.toLong()) {
                rawStart + dataSpec.length - 1L
            } else {
                null
            }
            val rangeHeader = if (rangeEnd != null) "bytes=$rawStart-$rangeEnd" else "bytes=$rawStart-"
            setRequestProperty("Range", rangeHeader)
        }

        val status = conn.responseCode
        if (status != HttpURLConnection.HTTP_PARTIAL && status != HttpURLConnection.HTTP_OK) {
            conn.disconnect()
            throw PlayPlayException("CDN 响应异常 (HTTP $status)")
        }

        val stream = conn.inputStream
        if (status == HttpURLConnection.HTTP_OK) {
            // Server ignored Range: skip to rawStart before decrypting.
            skipFully(stream, rawStart)
        }

        connection = conn
        inputStream = stream
        currentUri = dataSpec.uri

        val contentLength = conn.contentLengthLong
        remainingBytes = when {
            dataSpec.length != C.LENGTH_UNSET.toLong() -> dataSpec.length
            status == HttpURLConnection.HTTP_PARTIAL && contentLength > 0L -> contentLength
            status == HttpURLConnection.HTTP_OK && contentLength > rawStart -> contentLength - rawStart
            else -> C.LENGTH_UNSET.toLong()
        }

        transferStarted(dataSpec)
        return remainingBytes
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (remainingBytes == 0L) return C.RESULT_END_OF_INPUT
        val stream = inputStream ?: return C.RESULT_END_OF_INPUT
        val key = audioKey ?: throw IOException("Missing PlayPlay audio key")

        val toRead = if (remainingBytes != C.LENGTH_UNSET.toLong()) {
            minOf(length.toLong(), remainingBytes).toInt()
        } else {
            length
        }

        val encrypted = ByteArray(toRead)
        val n = stream.read(encrypted, 0, toRead)
        if (n < 0) return C.RESULT_END_OF_INPUT

        val chunk = if (n == encrypted.size) encrypted else encrypted.copyOf(n)
        val plain = crypto.decryptRange(key, rawFileOffset, chunk)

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
        try {
            inputStream?.close()
        } catch (_: IOException) {
            // Ignore close errors.
        } finally {
            inputStream = null
            connection?.disconnect()
            connection = null
            if (currentUri != null) {
                currentUri = null
                transferEnded()
            }
        }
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
}

@OptIn(UnstableApi::class)
internal class PlayPlayMediaSource(
    val request: PlayPlayTrackRequest,
    private val client: PlayPlayDesktopClient,
    override val mediaId: String
) : SessionMediaSource {
    override val gate = WidevineStartGate(requiresLicense = false)
    private val resolvedCache = AtomicReference<PlayPlayResolvedTrack?>(null)

    override fun create(context: Context, handler: Handler, onLicensed: () -> Unit): MediaSource {
        val dataSourceFactory = DataSource.Factory {
            PlayPlayOggDataSource(request, client, resolvedCache)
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
    }
}

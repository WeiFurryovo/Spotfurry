package com.weifurry.spotfurry.data.spotify

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import java.io.IOException
import java.net.CookieHandler
import java.net.URL
import javax.net.ssl.HttpsURLConnection
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

private const val MAX_BYTES = 512 * 1024
private const val MAX_BITMAP_EDGE = 320
private const val TIMEOUT_MS = 5_000
private val supportedTypes = setOf("image/jpeg", "image/png", "image/webp")

internal val spotifyCovers = SpotifyCoverCache<Bitmap>({ it.allocationByteCount }, ::downloadSpotifyCover)

/** Use a separate, anonymous HTTPS request even when the metadata came from an authorized call. */
internal suspend fun downloadSpotifyCover(url: String): Bitmap? = withContext(Dispatchers.IO) {
    try {
        if (!isSpotifyCoverUrl(url) || CookieHandler.getDefault() != null) return@withContext null
        val connection = URL(url).openConnection() as HttpsURLConnection
        try {
            connection.useCaches = false
            connection.instanceFollowRedirects = false
            connection.connectTimeout = TIMEOUT_MS
            connection.readTimeout = TIMEOUT_MS
            connection.setRequestProperty("Cache-Control", "no-store")
            connection.setRequestProperty("Accept-Encoding", "identity")
            connection.setRequestProperty("Accept", supportedTypes.joinToString())
            if (connection.responseCode != 200) return@withContext null
            val type = connection.contentType?.substringBefore(';')?.trim()?.lowercase()
            if (type !in supportedTypes) return@withContext null
            val length = connection.contentLengthLong
            if (length > MAX_BYTES || length == 0L) return@withContext null
            val bytes = ByteArray(if (length > 0) length.toInt() + 1 else MAX_BYTES + 1)
            var count = 0
            val start = System.nanoTime()
            connection.inputStream.use { stream ->
                while (count < bytes.size) {
                    currentCoroutineContext().ensureActive()
                    if (System.nanoTime() - start > TIMEOUT_MS * 1_000_000L) return@withContext null
                    val read = stream.read(bytes, count, bytes.size - count)
                    if (read < 0) break
                    count += read
                }
            }
            if (count == 0 || count == bytes.size || (length > 0 && count.toLong() != length)) {
                return@withContext null
            }
            currentCoroutineContext().ensureActive()
            val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, count, options)
            if (options.outMimeType != type || options.outWidth !in 1..MAX_COVER_EDGE ||
                options.outHeight !in 1..MAX_COVER_EDGE) return@withContext null
            options.inJustDecodeBounds = false
            options.inSampleSize = 1
            val edge = maxOf(options.outWidth, options.outHeight)
            while (edge > MAX_BITMAP_EDGE * options.inSampleSize) options.inSampleSize *= 2
            BitmapFactory.decodeByteArray(bytes, 0, count, options)
        } finally {
            connection.disconnect()
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: IOException) {
        null
    } catch (_: RuntimeException) {
        null
    }
}

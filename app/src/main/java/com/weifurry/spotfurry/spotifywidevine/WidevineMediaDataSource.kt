package com.weifurry.spotfurry.spotifywidevine

import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.ByteArrayDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.TransferListener
import androidx.media3.exoplayer.drm.ExoMediaDrm
import androidx.media3.exoplayer.drm.MediaDrmCallback
import androidx.media3.exoplayer.drm.MediaDrmCallbackException
import java.io.IOException
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference

/**
 * Zero-loopback Media3 DataSource for Spotify Widevine HLS tracks:
 * - Serves `spotfurry-wv://manifest/<fileId>.m3u8` directly from memory (no cleartext HTTP server).
 * - Serves `spotfurry-wv://audio/<fileId>.m4a` via HTTPS CDN URLs with automatic failover and
 *   native HTTP Range forwarding for HLS `EXT-X-BYTERANGE` segments.
 */
@OptIn(UnstableApi::class)
internal class WidevineMediaDataSourceFactory(
    private val httpFactory: DataSource.Factory =
        DefaultHttpDataSource.Factory()
            .setUserAgent(SpotifyWebSessionClient.WEB_USER_AGENT)
            .setConnectTimeoutMs(15_000)
            .setReadTimeoutMs(15_000)
            .setAllowCrossProtocolRedirects(false)
) : DataSource.Factory {
    private val currentTrack = AtomicReference<ResolvedWidevineTrack?>(null)

    fun setActiveTrack(track: ResolvedWidevineTrack?) {
        currentTrack.set(track)
    }

    override fun createDataSource(): DataSource =
        WidevineMediaDataSource(
            trackProvider = { currentTrack.get() },
            httpFactory = httpFactory
        )
}

@OptIn(UnstableApi::class)
private class WidevineMediaDataSource(
    private val trackProvider: () -> ResolvedWidevineTrack?,
    private val httpFactory: DataSource.Factory
) : DataSource {
    private val listeners = mutableListOf<TransferListener>()
    private var activeDelegate: DataSource? = null
    private var activeUri: Uri? = null

    override fun addTransferListener(transferListener: TransferListener) {
        listeners += transferListener
        activeDelegate?.addTransferListener(transferListener)
    }

    override fun open(dataSpec: DataSpec): Long {
        val uri = dataSpec.uri
        if (uri.scheme != WidevineMediaUri.SCHEME) {
            val delegate = httpFactory.createDataSource().also { attachListeners(it) }
            activeDelegate = delegate
            activeUri = uri
            return delegate.open(dataSpec)
        }

        val track = trackProvider() ?: throw IOException("当前没有已解析的 Widevine 曲目")
        return when (uri.host) {
            WidevineMediaUri.HOST_MANIFEST -> {
                val bytes = track.rewrittenM3u8.toByteArray(Charsets.UTF_8)
                val delegate = ByteArrayDataSource(bytes).also { attachListeners(it) }
                activeDelegate = delegate
                activeUri = uri
                delegate.open(dataSpec)
            }
            WidevineMediaUri.HOST_AUDIO -> {
                var lastError: IOException? = null
                for (cdnUrl in track.cdnUrls) {
                    val delegate = httpFactory.createDataSource().also { attachListeners(it) }
                    val targetUri = Uri.parse(cdnUrl)
                    val rewrittenSpec = dataSpec.buildUpon().setUri(targetUri).build()
                    try {
                        val length = delegate.open(rewrittenSpec)
                        activeDelegate = delegate
                        activeUri = targetUri
                        return length
                    } catch (e: IOException) {
                        runCatching { delegate.close() }
                        lastError = e
                    }
                }
                throw lastError ?: IOException("所有 Spotify 音频 CDN 节点均不可达")
            }
            else -> throw IOException("未知的 Widevine 内部 URI: $uri")
        }
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        val delegate = activeDelegate ?: return -1
        return delegate.read(buffer, offset, length)
    }

    override fun getUri(): Uri? = activeDelegate?.uri ?: activeUri

    override fun getResponseHeaders(): Map<String, List<String>> =
        activeDelegate?.responseHeaders ?: emptyMap()

    override fun close() {
        val delegate = activeDelegate
        activeDelegate = null
        activeUri = null
        delegate?.close()
    }

    private fun attachListeners(delegate: DataSource) {
        for (listener in listeners) {
            delegate.addTransferListener(listener)
        }
    }
}

/**
 * Direct Kotlin Media3 [MediaDrmCallback] bridging Android's system Widevine CDM
 * to [SpotifyWidevineLicenseClient] without any local loopback HTTP relay.
 */
@OptIn(UnstableApi::class)
internal class SpotifyWidevineDrmCallback(
    private val licenseClient: SpotifyWidevineLicenseClient
) : MediaDrmCallback {
    override fun executeProvisionRequest(
        uuid: UUID,
        request: ExoMediaDrm.ProvisionRequest
    ): MediaDrmCallback.Response {
        val uri = Uri.parse(request.defaultUrl.ifBlank { "https://www.googleapis.com" })
        val spec = DataSpec(uri)
        return try {
            val response = licenseClient.postProvision(request.defaultUrl, request.data)
            MediaDrmCallback.Response(response)
        } catch (e: Exception) {
            throw MediaDrmCallbackException(spec, uri, emptyMap(), 0L, e)
        }
    }

    override fun executeKeyRequest(
        uuid: UUID,
        request: ExoMediaDrm.KeyRequest
    ): MediaDrmCallback.Response {
        val uri = Uri.parse("https://spclient.wg.spotify.com${SpotifyWidevineLicenseClient.LICENSE_PATH}")
        val spec = DataSpec(uri)
        return try {
            val response = licenseClient.postLicense(request.data)
            MediaDrmCallback.Response(response)
        } catch (e: Exception) {
            throw MediaDrmCallbackException(spec, uri, emptyMap(), 0L, e)
        }
    }
}

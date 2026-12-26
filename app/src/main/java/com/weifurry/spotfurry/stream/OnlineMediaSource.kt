package com.weifurry.spotfurry.stream

import android.content.Context
import android.net.Uri
import android.os.Handler
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Tracks
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.exoplayer.dash.DashMediaSource
import androidx.media3.exoplayer.dash.manifest.DashManifest
import androidx.media3.exoplayer.dash.manifest.DashManifestParser
import androidx.media3.exoplayer.drm.DrmSessionEventListener
import androidx.media3.exoplayer.drm.DrmSessionManager
import androidx.media3.exoplayer.drm.KeyRequestInfo
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import com.weifurry.spotfurry.widevine.WidevineLicense
import com.weifurry.spotfurry.widevine.WidevineStartGate
import com.weifurry.spotfurry.widevine.drmManager
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.URI
import javax.net.ssl.SSLException

@OptIn(UnstableApi::class)
internal interface SessionMediaSource {
    val gate: WidevineStartGate
    val mediaId: String
    fun create(context: Context, handler: Handler, onLicensed: () -> Unit): MediaSource
    fun close()
}

@OptIn(UnstableApi::class)
private class StreamDataSource(source: OnlineInput) : BaseDataSource(true) {
    private val http = StreamTransport(source)
    private var current: Uri? = null
    override fun getUri() = current
    override fun open(dataSpec: DataSpec): Long {
        if (dataSpec.httpMethod != DataSpec.HTTP_METHOD_GET || dataSpec.httpBody != null) throw StreamFailure(StreamIssue.ADDRESS)
        transferInitializing(dataSpec)
        val size = safeIo { http.open(dataSpec.uri.toString(), dataSpec.position, dataSpec.length) }
        current = dataSpec.uri
        transferStarted(dataSpec)
        return size
    }
    override fun read(buffer: ByteArray, offset: Int, length: Int): Int =
        safeIo { http.read(buffer, offset, length) }.also { if (it > 0) bytesTransferred(it) }
    override fun close() {
        try { safeIo { http.close() } } finally {
            if (current != null) {
                current = null
                transferEnded()
            }
        }
    }
    private inline fun <T> safeIo(block: () -> T): T = try {
        block()
    } catch (e: Exception) {
        throw when (e) {
            is StreamFailure -> e
            is SocketTimeoutException -> StreamFailure(StreamIssue.TIMEOUT)
            is SSLException -> StreamFailure(StreamIssue.TLS)
            else -> StreamFailure(StreamIssue.NETWORK)
        }
    }
}

/** Fresh per play. Custom manifests can never choose or redirect the authorized license server. */
@OptIn(UnstableApi::class)
internal class OnlineMediaSource(val input: OnlineInput, override val mediaId: String) : SessionMediaSource {
    override val gate = WidevineStartGate(requiresLicense = input.license != null)
    @Volatile private var demoLicense: URI? = null
    private val license = input.license?.let { endpoint ->
        WidevineLicense(server = {
            if (input.sample == StreamSample.WIDEVINE) demoLicense ?: throw IOException("Missing test license")
            else endpoint
        })
    }

    override fun create(context: Context, handler: Handler, onLicensed: () -> Unit): MediaSource {
        val http = DataSource.Factory { StreamDataSource(input) }
        val factory: MediaSource.Factory = when (input.format) {
            StreamFormat.HLS -> HlsMediaSource.Factory(http).setAllowChunklessPreparation(false)
            StreamFormat.DASH -> DashMediaSource.Factory(http).apply {
                if (input.sample == StreamSample.WIDEVINE) {
                    val parser = DashManifestParser()
                    setManifestParser { uri, stream ->
                        if (uri.toString() != input.manifest.toString()) throw StreamFailure(StreamIssue.ADDRESS)
                        parser.parse(uri, stream).also { demoLicense = testLicense(it) }
                    }
                }
            }
        }
        val item = MediaItem.Builder().setMediaId(mediaId).setUri(input.manifest.toString())
            .setMimeType(if (input.format == StreamFormat.HLS) MimeTypes.APPLICATION_M3U8 else MimeTypes.APPLICATION_MPD)
            .setMediaMetadata(MediaMetadata.Builder().setTitle(input.title).setArtist(input.label).build())
        input.license?.let { server ->
            item.setDrmConfiguration(MediaItem.DrmConfiguration.Builder(C.WIDEVINE_UUID)
                .setLicenseUri(server.toString()).setForceDefaultLicenseUri(true)
                .setPlayClearContentWithoutKey(false).build())
        }
        val manager = license?.drmManager() ?: DrmSessionManager.DRM_UNSUPPORTED
        val media = factory.setLoadErrorHandlingPolicy(DefaultLoadErrorHandlingPolicy(1))
            .setDrmSessionManagerProvider { manager }.createMediaSource(item.build())
        if (license != null) media.addDrmEventListener(handler, object : DrmSessionEventListener {
            override fun onDrmKeysLoaded(windowIndex: Int, mediaPeriodId: MediaSource.MediaPeriodId?, keyRequestInfo: KeyRequestInfo) {
                onLicensed()
            }
        })
        return media
    }

    // Only the fixed DASH-IF test presentation carries a public test profile in its MPD.
    private fun testLicense(manifest: DashManifest): URI {
        for (index in 0 until manifest.periodCount) {
            for (group in manifest.getPeriod(index).adaptationSets) {
                if (group.type != C.TRACK_TYPE_AUDIO) continue
                for (track in group.representations) {
                    val drm = track.format.drmInitData ?: continue
                    for (i in 0 until drm.schemeDataCount) {
                        if (drm[i].uuid != C.WIDEVINE_UUID) continue
                        input.confirmedDemoLicense(drm[i].licenseServerUrl)?.let { return it }
                    }
                }
            }
        }
        throw StreamFailure(StreamIssue.LICENSE)
    }

    override fun close() {
        gate.close()
        license?.close()
        demoLicense = null
    }
}

@OptIn(UnstableApi::class)
internal fun Tracks.hasClearAudio(): Boolean {
    var found = false
    for (group in groups) {
        if (group.type == C.TRACK_TYPE_VIDEO && group.isSelected) return false
        if (group.type != C.TRACK_TYPE_AUDIO) continue
        for (i in 0 until group.length) {
            if (!group.isTrackSelected(i)) continue
            if (group.getTrackFormat(i).drmInitData != null) return false
            found = true
        }
    }
    return found
}

internal fun streamIssue(code: Int, cause: Throwable?): StreamIssue {
    generateSequence(cause) { it.cause }.take(12).filterIsInstance<StreamFailure>().firstOrNull()?.let { return it.issue }
    return when (code) {
        PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW -> StreamIssue.LIVE
        PlaybackException.ERROR_CODE_DRM_PROVISIONING_FAILED -> StreamIssue.PROVISION
        PlaybackException.ERROR_CODE_DRM_LICENSE_ACQUISITION_FAILED, PlaybackException.ERROR_CODE_DRM_LICENSE_EXPIRED,
        PlaybackException.ERROR_CODE_DRM_DISALLOWED_OPERATION -> StreamIssue.LICENSE
        PlaybackException.ERROR_CODE_DRM_CONTENT_ERROR, PlaybackException.ERROR_CODE_DRM_SCHEME_UNSUPPORTED -> StreamIssue.PROTECTED
        PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT -> StreamIssue.TIMEOUT
        PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED, PlaybackException.ERROR_CODE_IO_UNSPECIFIED -> StreamIssue.NETWORK
        PlaybackException.ERROR_CODE_PARSING_MANIFEST_MALFORMED, PlaybackException.ERROR_CODE_PARSING_MANIFEST_UNSUPPORTED,
        PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED, PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED -> StreamIssue.MANIFEST
        PlaybackException.ERROR_CODE_DECODER_INIT_FAILED, PlaybackException.ERROR_CODE_DECODING_FAILED,
        PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED -> StreamIssue.DECODER
        PlaybackException.ERROR_CODE_AUDIO_TRACK_INIT_FAILED, PlaybackException.ERROR_CODE_AUDIO_TRACK_WRITE_FAILED -> StreamIssue.NO_OUTPUT
        else -> StreamIssue.OTHER
    }
}

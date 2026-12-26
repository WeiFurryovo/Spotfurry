package com.weifurry.spotfurry.widevine

import android.content.Context
import com.weifurry.spotfurry.stream.SessionMediaSource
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
import androidx.media3.datasource.ContentDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.exoplayer.drm.*
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import androidx.media3.extractor.mp4.FragmentedMp4Extractor
import androidx.media3.extractor.text.SubtitleParser
import java.io.IOException
import java.util.UUID

/** Owned by one local MediaSession playback. Media3 and the system CDM own all key material. */
@OptIn(UnstableApi::class)
internal class WidevineMediaSource(private val input: WidevineInput, override val mediaId: String) : SessionMediaSource {
    override val gate = WidevineStartGate()
    private val license = WidevineLicense(input)

    override fun create(context: Context, handler: Handler, onLicensed: () -> Unit): MediaSource {
        val item = MediaItem.Builder()
            .setMediaId(mediaId)
            .setUri(Uri.parse(input.file.location))
            .setMimeType(MimeTypes.AUDIO_MP4)
            .setMediaMetadata(MediaMetadata.Builder().setTitle(input.file.title).setArtist("Widevine 文件测试").build())
            .setDrmConfiguration(MediaItem.DrmConfiguration.Builder(C.WIDEVINE_UUID)
                .setLicenseUri(input.server.toString())
                .setForceDefaultLicenseUri(true)
                .setPlayClearContentWithoutKey(false)
                .build())
            .build()
        val media = ProgressiveMediaSource.Factory(
            DataSource.Factory { ContentDataSource(context.applicationContext) },
            FragmentedMp4Extractor.newFactory(SubtitleParser.Factory.UNSUPPORTED)
        ).setDrmSessionManagerProvider { license.drmManager() }.createMediaSource(item)
        media.addDrmEventListener(handler, object : DrmSessionEventListener {
            override fun onDrmKeysLoaded(windowIndex: Int, mediaPeriodId: MediaSource.MediaPeriodId?, keyRequestInfo: KeyRequestInfo) {
                onLicensed()
            }
        })
        return media
    }

    override fun close() {
        gate.close()
        license.close()
    }
}

@OptIn(UnstableApi::class)
internal fun WidevineLicense.drmManager() = DefaultDrmSessionManager.Builder()
    .setUuidAndExoMediaDrmProvider(C.WIDEVINE_UUID, FrameworkMediaDrm.DEFAULT_PROVIDER)
    .setSessionKeepaliveMs(C.TIME_UNSET)
    .setLoadErrorHandlingPolicy(DefaultLoadErrorHandlingPolicy(0))
    .setPlayClearSamplesWithoutKeys(false)
    .build(ConfirmedLicenseCallback(this))

@OptIn(UnstableApi::class)
private class ConfirmedLicenseCallback(private val license: WidevineLicense) : MediaDrmCallback {
    // Provisioning is a separate system operation. Never forward a CDM-supplied URL.
    override fun executeProvisionRequest(uuid: UUID, request: ExoMediaDrm.ProvisionRequest): MediaDrmCallback.Response =
        rejected()

    override fun executeKeyRequest(uuid: UUID, request: ExoMediaDrm.KeyRequest): MediaDrmCallback.Response {
        if (uuid != C.WIDEVINE_UUID) rejected()
        return try {
            MediaDrmCallback.Response.Builder(license.request(request.data)).build()
        } catch (_: Exception) {
            rejected()
        }
    }

    private fun rejected(): Nothing {
        val sanitized = DataSpec.Builder().setUri(Uri.EMPTY).build()
        throw MediaDrmCallbackException(sanitized, Uri.EMPTY, emptyMap(), 0L, IOException("DRM request failed"))
    }
}

@OptIn(UnstableApi::class)
internal fun Tracks.hasWidevineAudio(allowUnselectedVideo: Boolean = false): Boolean {
    var found = false
    for (group in groups) {
        if (group.type == C.TRACK_TYPE_VIDEO && (!allowUnselectedVideo || group.isSelected)) return false
        if (group.type != C.TRACK_TYPE_AUDIO) continue
        for (i in 0 until group.length) {
            if (!group.isTrackSelected(i)) continue
            val drm = group.getTrackFormat(i).drmInitData ?: return false
            if (drm.schemeType != C.CENC_TYPE_cenc && drm.schemeType != C.CENC_TYPE_cbcs) return false
            if ((0 until drm.schemeDataCount).none { drm[it].uuid == C.WIDEVINE_UUID && drm[it].hasData() }) return false
            found = true
        }
    }
    return found
}

internal fun widevineFailure(code: Int): WidevineStep = when (code) {
    PlaybackException.ERROR_CODE_DRM_LICENSE_EXPIRED -> WidevineStep.EXPIRED
    PlaybackException.ERROR_CODE_DRM_LICENSE_ACQUISITION_FAILED,
    PlaybackException.ERROR_CODE_DRM_DISALLOWED_OPERATION -> WidevineStep.DENIED
    PlaybackException.ERROR_CODE_DRM_PROVISIONING_FAILED -> WidevineStep.PROVISIONING
    PlaybackException.ERROR_CODE_DRM_SCHEME_UNSUPPORTED,
    PlaybackException.ERROR_CODE_DRM_DEVICE_REVOKED,
    PlaybackException.ERROR_CODE_DRM_SYSTEM_ERROR -> WidevineStep.DEVICE
    PlaybackException.ERROR_CODE_DRM_CONTENT_ERROR,
    PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED,
    PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED -> WidevineStep.FORMAT
    else -> WidevineStep.FAILED
}

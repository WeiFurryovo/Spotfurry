package com.weifurry.spotfurry.stream

import com.weifurry.spotfurry.widevine.WidevineInput
import java.net.URI

internal enum class StreamFormat { HLS, DASH }

/** Only anonymous, user-confirmed HTTPS resources. No account, credentials or persistent URL state. */
internal class OnlineInput private constructor(
    val manifest: URI, val format: StreamFormat, val license: URI?
) {
    val sample get() = StreamSample.entries.firstOrNull { manifest.toString() == it.url && license?.toString() == it.license }
    val title get() = sample?.title ?: manifest.host
    val label get() = if (license == null) format.name else "${format.name} · Widevine"
    override fun toString() = "OnlineInput($label)"

    fun permits(uri: URI): Boolean = uri.scheme == "https" && uri.host.equals(manifest.host, true) &&
        uri.rawAuthority == uri.host && uri.rawFragment == null && uri.rawQuery == null &&
        uri.rawPath?.startsWith("/") == true && uri.toASCIIString().length <= 4096

    fun confirmedDemoLicense(address: String?): URI? {
        if (sample != StreamSample.WIDEVINE || address == null || address.length > 250) return null
        val uri = runCatching { URI(address.trim()) }.getOrNull() ?: return null
        val approved = license ?: return null
        if (uri.scheme != "https" || uri.rawAuthority != approved.host || uri.rawPath != approved.path ||
            uri.rawFragment != null || !uri.rawQuery.orEmpty().matches(Regex("pX=[a-zA-Z0-9_-]{1,48}"))
        ) return null
        return uri
    }

    companion object {
        fun selected(url: String?, server: String? = null): OnlineInput? {
            val uri = WidevineInput.httpsEndpoint(url) ?: return null
            val type = when (uri.path.substringAfterLast('.', "").lowercase()) {
                "m3u8" -> StreamFormat.HLS
                "mpd" -> StreamFormat.DASH
                else -> return null
            }
            val license = if (server == null) null else WidevineInput.httpsEndpoint(server) ?: return null
            return OnlineInput(uri, type, license)
        }
    }
}

// Public test signals. No songs, credentials, certificate requests or bundled streams.
internal enum class StreamSample(val title: String, val url: String, val license: String? = null) {
    HLS("Apple BipBop", "https://devstreaming-cdn.apple.com/videos/streaming/examples/img_bipbop_adv_example_fmp4/a1/prog_index.m3u8"),
    DASH("DASH-IF TestPic", "https://livesim2.dashif.org/vod/testpic_2s/audio.mpd"),
    WIDEVINE("DASH-IF TestPic 直播", "https://livesim2.dashif.org/livesim2/utc_direct/drm_EZDRM-1-key-cbcs/testpic_2s/audio.mpd",
        "https://widevine-dash.ezdrm.com/proxy");

    fun input() = requireNotNull(OnlineInput.selected(url, license))
}

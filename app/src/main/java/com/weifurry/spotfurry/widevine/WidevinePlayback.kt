package com.weifurry.spotfurry.widevine

import com.weifurry.spotfurry.audio.LocalDocument
import com.weifurry.spotfurry.audio.TrialPhase
import com.weifurry.spotfurry.diagnostics.WidevineSessionStatus
import java.net.URI

/** A catalog item and a Web API login do not supply a licensed Media3 source. */
internal enum class SpotifyWidevineAccess(val label: String, val detail: String) {
    SIGNED_OUT("未登录 Spotify", "登录后可浏览曲库。本版未接入本机播放授权。"),
    UNAVAILABLE("曲目不可用", "这首歌在当前音乐库中不可播放。"),
    NO_PROVIDER("未接入本机授权", "现有 Spotify 登录可用于音乐库和遥控，无法提供这首歌的原生音源和许可证。")
}

internal fun spotifyWidevineAccess(signedIn: Boolean, available: Boolean = true) = when {
    !signedIn -> SpotifyWidevineAccess.SIGNED_OUT
    !available -> SpotifyWidevineAccess.UNAVAILABLE
    else -> SpotifyWidevineAccess.NO_PROVIDER
}

/** Scoped to a single in-memory library selection. Never cache the track or device check. */
internal class SpotifyTrackCheck(private val song: String, private val account: Long, private val epoch: Long?) {
    fun current(track: String?, generation: Long, watchEpoch: Long?) =
        epoch != null && epoch == watchEpoch && account == generation && song == track
}

/** Only the app's document picker and the separately confirmed server can supply a test source. */
internal class WidevineInput private constructor(val file: LocalDocument, val server: URI) {
    override fun toString() = "WidevineInput"

    companion object {
        fun selected(file: LocalDocument?, address: String?): WidevineInput? {
            if (file == null) return null
            return WidevineInput(file, httpsEndpoint(address) ?: return null)
        }

        fun httpsEndpoint(address: String?): URI? {
            if (address == null || address.length !in 1..512) return null
            val uri = runCatching { URI(address) }.getOrNull() ?: return null
            val host = uri.host ?: return null
            if (uri.scheme != "https" || uri.rawAuthority != host || uri.userInfo != null ||
                uri.rawQuery != null || uri.rawFragment != null || !host.matches(domain) ||
                host.endsWith(".local", true) || host.endsWith(".localhost", true) ||
                listOf("spotify.com", "spotify.link", "scdn.co", "spotifycdn.com").any {
                    host.equals(it, true) || host.endsWith(".$it", true)
                } ||
                !uri.rawPath.orEmpty().matches(path) || uri.normalize() != uri
            ) return null
            return uri
        }

        private val domain = Regex("(?:[A-Za-z0-9-]{1,63}\\.)+[A-Za-z]{2,63}")
        private val path = Regex("[A-Za-z0-9._~/-]*")
    }
}

internal enum class WidevineStep(val label: String) {
    READING("检查加密音轨"), LICENSE("等待许可证"), BUFFERING("等待解码"),
    PLAYING("播放中"), PAUSED("已暂停"), STOPPED("已停止"), ENDED("已播完"),
    FORMAT("需要带 Widevine 的加密 fMP4 音轨"), OUTPUT("音频输出已断开"), TIMEOUT("等待超时"),
    DENIED("未取得有效许可证"), EXPIRED("许可证已过期"), DEVICE("系统 DRM 不可用"),
    PROVISIONING("设备需要预配"), FAILED("音频读取或解码失败")
}

/** One instance per MediaSource. Late callbacks retain their own closed gate, never a new one. */
internal class WidevineStartGate(private val requiresLicense: Boolean = true) {
    private var closed = false
    private var audio = false
    private var licensed = !requiresLicense
    private var requested = false
    val prepared get() = !closed && audio && licensed
    val pendingStep get() = when {
        !audio -> WidevineStep.READING
        !licensed -> WidevineStep.LICENSE
        else -> WidevineStep.BUFFERING
    }

    fun onProtectedAudio() { if (!closed && requiresLicense) audio = true }
    fun onClearAudio() { if (!closed && !requiresLicense) audio = true }
    fun onLicense() { if (!closed) licensed = true }
    fun requestResume(): Boolean {
        if (!prepared) return false
        requested = true
        return true
    }
    fun close() { closed = true }

    fun takeStart(phase: TrialPhase, safeOutput: Boolean): Boolean {
        if (!prepared || phase != TrialPhase.PREPARING || !safeOutput || requested) return false
        requested = true
        return true
    }
}

internal fun canOpenProtectedFile(status: WidevineSessionStatus?, watchBusy: Boolean): Boolean =
    !watchBusy && status == WidevineSessionStatus.READY

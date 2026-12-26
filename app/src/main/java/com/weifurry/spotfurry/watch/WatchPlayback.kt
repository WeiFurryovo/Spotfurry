package com.weifurry.spotfurry.watch

import com.weifurry.spotfurry.data.spotify.CONTROL_PLAYBACK
import com.weifurry.spotfurry.data.spotify.SpotifyLibrarySong
import com.weifurry.spotfurry.data.spotify.SpotifySession
import com.weifurry.spotfurry.data.spotify.WEB_STREAMING
import com.weifurry.spotfurry.playback.WatchPhase

internal enum class WatchAccess(val label: String, val detail: String) {
    LOGIN("请先登录 Spotify", "扫码只用于授权，播放时无需手机。"),
    UNKNOWN("需更新登录授权", "原登录没有权限记录，请重新扫码。"),
    STREAMING("缺少 streaming 权限", "请在配对服务的 SPOTIFY_SCOPES 保留原权限并加入 streaming，然后重新扫码。"),
    CONTROL("缺少点播权限", "请加入 user-modify-playback-state 后重新扫码。"),
    GRANTED("手表播放已授权", "需要 Spotify Premium、手表联网和系统受保护媒体支持。")
}

internal fun watchAccess(signedIn: Boolean, scopes: Set<String>?): WatchAccess = when {
    !signedIn -> WatchAccess.LOGIN
    scopes == null -> WatchAccess.UNKNOWN
    WEB_STREAMING !in scopes -> WatchAccess.STREAMING
    CONTROL_PLAYBACK !in scopes -> WatchAccess.CONTROL
    else -> WatchAccess.GRANTED
}

internal fun SpotifySession.watchAccess() = watchAccess(hasSession(), grantedScopes())

internal enum class WatchStage(val title: String) {
    LOADING("正在启动播放器"), PAGE("正在加载播放组件"), TAP("轻点开始播放"), CONNECTING("正在连接 Spotify"),
    STARTING("正在向手表点歌"), BUFFERING("等待播放进度"), PLAYING("播放中"), PAUSED("已暂停"), FAILED("播放已停止")
}

internal enum class WatchAction { PAUSE, RESUME, PREVIOUS, NEXT, SEEK, STOP }

internal class WatchRequest(
    val number: Long,
    val account: Long,
    val epoch: Long,
    val songs: List<SpotifyLibrarySong>
) {
    init { require(songs.size in 1..10 && songs.all { it.remoteUri != null }) }
}

internal data class WatchIssue(val code: String, val detail: String)

internal fun browserIssue(reason: String): WatchIssue = when (reason) {
    "extension", "page" -> WatchIssue("W-PAGE", "无法打开内置播放页，请重试。")
    "disconnected", "crash", "memory" -> WatchIssue("W-ENGINE", "浏览器已退出。请关闭其他应用再重试。")
    "eme" -> WatchIssue("W-EME", "浏览器不支持受保护媒体。可在开发者选项查看系统 Widevine。")
    "script" -> WatchIssue("W-SDK", "无法加载 Spotify 播放组件，请检查手表网络和时间。")
    "initialization_error" -> WatchIssue("W-INIT", "Spotify 初始化失败。请检查设备的 Widevine 支持和预配状态。")
    "authentication_error" -> WatchIssue("W-AUTH", "Spotify 未接受当前授权，请检查 streaming 权限并重新扫码。")
    "account_error" -> WatchIssue("W-PLAN", "当前账号无法使用播放 SDK，请确认 Premium 订阅。")
    "autoplay_failed" -> WatchIssue("W-TAP", "浏览器未允许起播，请重试并轻点播放。")
    "playback_error" -> WatchIssue("W-PLAY", "Spotify 无法播放，请检查手表网络、受保护媒体和曲目可用性。")
    "command" -> WatchIssue("W-CTRL", "播放操作未完成，请重新选择曲目。")
    "offline", "connect" -> WatchIssue("W-CONNECT", "手表播放端未连上 Spotify，请检查网络后重试。")
    else -> WatchIssue("W-STATE", "未能确认本机播放状态，请重试。")
}

internal data class WatchFrame(
    val uri: String, val linked: String, val position: Long, val duration: Long,
    val paused: Boolean, val loading: Boolean, val previous: Boolean, val next: Boolean,
    val seek: Boolean, val pause: Boolean, val resume: Boolean
)

internal data class WatchStatus(
    val request: WatchRequest,
    val stage: WatchStage = WatchStage.LOADING,
    val song: SpotifyLibrarySong = request.songs.first(),
    val frame: WatchFrame? = null,
    val mediaActive: Boolean? = null,
    val issue: WatchIssue? = null
) {
    val phase get() = when (stage) {
        WatchStage.PLAYING -> WatchPhase.PLAYING
        WatchStage.PAUSED -> WatchPhase.PAUSED
        else -> WatchPhase.WAITING
    }
    val transport get() = stage == WatchStage.PLAYING || stage == WatchStage.PAUSED
    val showBrowser get() = when (stage) {
        WatchStage.PAGE, WatchStage.TAP, WatchStage.CONNECTING, WatchStage.STARTING -> true
        WatchStage.BUFFERING -> frame == null || frame.loading
        else -> false
    }
    val position get() = frame?.position ?: 0L
    val duration get() = frame?.duration ?: 0L
    val toggle get() = if (stage == WatchStage.PAUSED) WatchAction.RESUME else WatchAction.PAUSE

    fun allows(action: WatchAction): Boolean = when (action) {
        WatchAction.STOP -> true
        WatchAction.PAUSE -> stage == WatchStage.PLAYING && frame?.pause == true
        WatchAction.RESUME -> stage == WatchStage.PAUSED && frame?.resume == true
        WatchAction.NEXT -> transport && frame?.next == true
        WatchAction.PREVIOUS -> transport && (frame?.previous == true || (position > 3_000 && frame?.seek == true))
        WatchAction.SEEK -> transport && frame?.seek == true && duration > 0
    }

    fun advance(sample: WatchFrame): WatchStatus? {
        if (!transport && stage != WatchStage.BUFFERING) return null
        if (!TRACK.matches(sample.uri)) return null
        if (sample.duration !in 1L..86_400_000L || sample.position !in 0L..sample.duration) return null
        val match = request.songs.firstOrNull { it.remoteUri == sample.uri || it.remoteUri == sample.linked } ?: return null
        if (frame == null && match.id != request.songs.first().id) return null
        val progressing = frame != null && frame.uri == sample.uri && !frame.paused && !frame.loading &&
            sample.position > frame.position
        val nextStage = when {
            sample.loading -> WatchStage.BUFFERING
            sample.paused -> WatchStage.PAUSED
            progressing || (stage == WatchStage.PLAYING && frame?.uri == sample.uri) -> WatchStage.PLAYING
            else -> WatchStage.BUFFERING
        }
        return copy(stage = nextStage, song = match, frame = sample)
    }

    private companion object {
        val TRACK = Regex("spotify:track:[a-zA-Z0-9]{22}")
    }
}

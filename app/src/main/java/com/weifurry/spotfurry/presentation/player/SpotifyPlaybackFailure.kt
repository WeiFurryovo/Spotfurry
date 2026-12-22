package com.weifurry.spotfurry.presentation.player

import com.weifurry.spotfurry.data.spotify.SpotifyApiException
import com.weifurry.spotfurry.data.spotify.SpotifySessionException
import com.weifurry.spotfurry.data.spotify.spotifyHint

/** Read access and permission for a specific command are independent. */
internal fun SpotfurryState.applySpotifyPlaybackFailure(
    error: Throwable,
    command: String? = null,
    inform: (String) -> Unit
) {
    val causes = generateSequence(error) { it.cause }.take(8).toList()
    val api = causes.filterIsInstance<SpotifyApiException>().firstOrNull()
    val reason = causes.filterIsInstance<SpotifySessionException>().firstOrNull()?.reason
    val hint = error.spotifyHint()
    when {
        reason == "CHANGED" -> return
        reason == "EXPIRED" || reason == "LOGIN" || api?.statusCode == 401 ->
            disconnectSpotify("Spotify 登录已过期")
        api?.statusCode == 429 || reason == "RATE_LIMIT" ->
            suspendSpotify("Spotify 暂时限制请求", hint)
        command != null && (api?.statusCode == 403 || reason == "SCOPE") -> {
            // A denied action does not revoke playback-read permission. Keep the
            // last confirmed snapshot and normal polling; never replay this action.
            inform("$command · $hint")
        }
        api?.statusCode == 403 || reason == "SCOPE" ->
            suspendSpotify("读取播放状态被拒绝", hint)
        api?.statusCode == 404 -> showSpotifyPlaybackNotice("没有可用播放设备", "请先在 Spotify 中选择设备")
        command != null -> inform("$command · $hint")
        else -> showSpotifyPlaybackNotice("无法读取 Spotify", hint)
    }
}

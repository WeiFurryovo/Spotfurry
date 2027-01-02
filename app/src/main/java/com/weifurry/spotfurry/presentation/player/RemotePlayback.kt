package com.weifurry.spotfurry.presentation.player

import androidx.navigation3.runtime.NavKey
import com.weifurry.spotfurry.connect.ConnectView
import com.weifurry.spotfurry.data.spotify.LibraryBinding
import com.weifurry.spotfurry.data.spotify.LibraryOrigin
import com.weifurry.spotfurry.data.spotify.READ_PLAYBACK
import com.weifurry.spotfurry.playback.DeviceCheck
import com.weifurry.spotfurry.data.spotify.SpotifyPlaybackSnapshot
import com.weifurry.spotfurry.data.spotify.SpotifyRepeatMode
import com.weifurry.spotfurry.data.spotify.SpotifySession
import com.weifurry.spotfurry.data.spotify.SpotifySessionException
import com.weifurry.spotfurry.playback.Access
import com.weifurry.spotfurry.playback.playbackAccess
import com.weifurry.spotfurry.presentation.model.RepeatMode
import com.weifurry.spotfurry.presentation.model.Track
import com.weifurry.spotfurry.presentation.navigation.NowPlayingScreen
import com.weifurry.spotfurry.presentation.navigation.QueueScreen
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal const val PAGER_PAGE_COVER = 0
internal const val PAGER_PAGE_PLAYER = 1
internal const val PAGER_PAGE_HOME = 2

/** The browser and player share a navigation destination but not a polling lifecycle. */
internal fun remoteTransportVisible(screen: NavKey?, settledPage: Int): Boolean =
    screen == QueueScreen ||
        (screen == NowPlayingScreen && (settledPage == PAGER_PAGE_COVER || settledPage == PAGER_PAGE_PLAYER))

/** A read is scoped to an explicit Connect choice, not just to the presence of Web credentials. */
internal suspend fun SpotfurryState.refreshRemotePlayback(
    generation: Int,
    session: SpotifySession,
    epoch: () -> Long?,
    visible: () -> Boolean,
    readPlayback: suspend (String) -> Result<SpotifyPlaybackSnapshot?>,
    inform: (String) -> Unit
): Boolean {
    val account = session.accountGeneration()
    val ticket = epoch() ?: return false
    if (!remoteSelected(account, ticket) || !acceptsSpotifyResult(generation) || !visible()) return false
    val read = beginSpotifyRead()
    fun current() = acceptsSpotifyResult(generation, read) && visible() && epoch() == ticket &&
        session.accountGeneration() == account && remoteSelected(account, ticket)
    val result = session.authorized(READ_PLAYBACK) { token ->
        // The user can exit or start watch playback while OAuth refresh is suspended.
        if (current()) readPlayback(token) else Result.failure(SpotifySessionException("CHANGED"))
    }
    currentCoroutineContext().ensureActive()
    if (!current()) return false
    val playback = result.getOrElse {
        applySpotifyPlaybackFailure(it, inform = inform)
        return false
    }
    if (playback == null) {
        showSpotifyPlaybackNotice("暂无远程播放", "在其他设备开始播放，或点 × 退出遥控")
        return false
    }
    if (playback.restricted) {
        showSpotifyPlaybackNotice("当前设备不支持遥控", "请在 Spotify 中切换播放设备")
        return false
    }
    val canControl = session.playbackAccess() == Access.GRANTED && playback.target != null
    applySnapshot(playback, LibraryBinding(LibraryOrigin.WEB, account), canControl)
    return playback.isPlaying
}

internal fun SpotfurryState.applyConnectView(view: ConnectView, generation: Int, epoch: Long?, now: Long) {
    if (view.owner.origin != LibraryOrigin.LOCAL || !remoteSelected(view.owner, epoch) ||
        !acceptsSpotifyResult(generation)) return
    val playback = view.playbackAt(now)
    when {
        playback != null -> applySnapshot(playback, view.owner, !playback.restricted && playback.target != null)
        view.check is DeviceCheck.Failed -> showSpotifyPlaybackNotice(view.status, "退出遥控后可重试")
        view.cluster == null -> showSpotifyPlaybackNotice(view.status, "正在同步播放设备")
        else -> showSpotifyPlaybackNotice("暂无远程播放", "在其他设备开始播放，或点 × 退出遥控")
    }
}

private fun SpotfurryState.applySnapshot(playback: SpotifyPlaybackSnapshot, owner: LibraryBinding, canControl: Boolean) {
    syncSpotifyPlayback(
        track = playback.toTrack(),
        progress = playback.progress,
        isPlaying = playback.isPlaying,
        shuffleEnabled = playback.shuffleEnabled,
        repeatMode = when (playback.repeatMode) {
            SpotifyRepeatMode.Off -> RepeatMode.Off
            SpotifyRepeatMode.Context -> RepeatMode.Queue
            SpotifyRepeatMode.Track -> RepeatMode.Track
        },
        volumePercent = playback.volumePercent.takeIf { canControl },
        controlAllowed = canControl,
        target = playback.target,
        owner = owner,
        deviceName = playback.deviceName,
        positionMs = playback.positionMs,
        disallowed = playback.disallowed
    )
}

private fun SpotifyPlaybackSnapshot.toTrack(): Track = Track(
    id = id,
    title = title,
    artist = artist,
    durationSeconds = durationSeconds,
    coverUrl = coverUrl,
    webUrl = webUrl,
    albumUrl = albumUrl,
    artistUrl = artistUrl
)

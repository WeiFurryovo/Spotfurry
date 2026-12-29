package com.weifurry.spotfurry.playback

import com.weifurry.spotfurry.data.spotify.SpotifyLibrarySong
import com.weifurry.spotfurry.data.spotify.SpotifySessionException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** A Spotify catalog selection is not a media URL. Bind each tap to the account that saw it. */
internal class SpotifySelection(val song: SpotifyLibrarySong, val account: Long)

/** Only an approved on-device SDK may implement this port. Both operations are main-thread,
 * non-blocking. The SDK owns account binding, playback authorization and media controls.
 * Acceptance is NOT evidence of audio output. No web sessions, tokens or media bytes cross here. */
internal interface AuthorizedSpotifyPlayer {
    val requiresWebSession: Boolean get() = true
    fun canStart(trackId: String, account: Long): Boolean
    fun requestStart(trackId: String, account: Long): Boolean
}

internal enum class SpotifyWatchAccess(val label: String, val detail: String) {
    SIGNED_OUT("未登录 Spotify", "请先登录以查看曲库。"),
    UNAVAILABLE("曲目不可用", "这首歌在当前音乐库中不可播放。"),
    NO_PROVIDER("本版仅支持遥控", "本版未接入 Spotify 本机播放器。重新登录或预配 Widevine 不会开启此功能。"),
    BUSY("本机正在使用", "请先停止当前播放。"),
    NOT_AUTHORIZED("本机暂不可用", "本机播放器未确认当前账号可播放这首歌。"),
    READY("在手表上播放", "由当前设备的授权播放器处理。")
}

/** Explicit destinations. Checking, rejecting or starting local playback never sends a Connect command. */
internal class SpotifyTrackRouter(
    private val generation: () -> Long,
    private val access: () -> Access,
    private val watch: PlaybackCoordinator,
    private val player: AuthorizedSpotifyPlayer? = null
) {
    fun watchAccess(selection: SpotifySelection): SpotifyWatchAccess = when {
        selection.account != generation() -> SpotifyWatchAccess.SIGNED_OUT
        player?.requiresWebSession != false && access() == Access.SIGN_IN -> SpotifyWatchAccess.SIGNED_OUT
        !selection.song.playable -> SpotifyWatchAccess.UNAVAILABLE
        player == null -> SpotifyWatchAccess.NO_PROVIDER
        watch.active.value != null -> SpotifyWatchAccess.BUSY
        player.canStart(selection.song.id, selection.account) -> SpotifyWatchAccess.READY
        else -> SpotifyWatchAccess.NOT_AUTHORIZED
    }

    fun requestOnWatch(selection: SpotifySelection, current: () -> Boolean): Boolean {
        val sdk = player ?: return false
        val epoch = watch.remoteEpoch ?: return false
        if (!current() || watchAccess(selection) != SpotifyWatchAccess.READY) return false
        if (!current() || epoch != watch.remoteEpoch || selection.account != generation()) return false
        return sdk.requestStart(selection.song.id, selection.account)
    }

    suspend fun requestRemote(
        selection: SpotifySelection,
        target: RemoteDevice,
        current: () -> Boolean,
        checkDevice: suspend () -> Result<DeviceCheck>,
        send: suspend (String, RemoteDevice, () -> Boolean) -> Result<Unit>
    ): Result<Unit> {
        val epoch = watch.remoteEpoch ?: return changed()
        val uri = selection.song.remoteUri ?: return changed()
        fun valid() = current() && epoch == watch.remoteEpoch && selection.account == generation() && access() == Access.GRANTED
        currentCoroutineContext().ensureActive()
        if (!valid()) return changed()
        val fresh = checkDevice().getOrElse { return Result.failure(it) }
        currentCoroutineContext().ensureActive()
        if (!valid()) return changed()
        if (!sameDestination(target, fresh)) return Result.failure(SpotifySessionException("DEVICE_CHANGED"))
        // The Web API authorization callback may suspend or run twice during a refresh.
        return send(uri, target, ::valid)
    }

    private fun changed(): Result<Unit> = Result.failure(SpotifySessionException("CHANGED"))
}

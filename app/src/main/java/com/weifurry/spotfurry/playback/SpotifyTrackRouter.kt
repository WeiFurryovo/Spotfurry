package com.weifurry.spotfurry.playback

import com.weifurry.spotfurry.data.spotify.LibraryBinding
import com.weifurry.spotfurry.data.spotify.LibraryOrigin
import com.weifurry.spotfurry.data.spotify.SpotifyLibrarySong
import com.weifurry.spotfurry.data.spotify.SpotifySessionException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** A Spotify catalog selection is not a media URL. Bind each tap to the account that saw it. */
internal class SpotifySelection(
    val song: SpotifyLibrarySong, val account: Long, val queue: WatchQueueSeed? = null,
    val binding: LibraryBinding = LibraryBinding(LibraryOrigin.WEB, account)
)

/** Only an approved on-device SDK may implement this port. Both operations are main-thread,
 * non-blocking. The SDK owns account binding, playback authorization and media controls.
 * Check current again immediately before dispatch after asynchronous connection.
 * No web sessions, tokens or media bytes cross here. */
internal interface AuthorizedSpotifyPlayer {
    val requiresWebSession: Boolean get() = true
    fun canStart(trackId: String, account: Long): Boolean
    suspend fun requestStart(trackId: String, account: Long, current: () -> Boolean): WatchStartResult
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
    private val player: AuthorizedSpotifyPlayer? = null,
    private val localGeneration: () -> Long? = { null }
) {
    fun watchAccess(selection: SpotifySelection): SpotifyWatchAccess = when {
        selection.account != generation() -> SpotifyWatchAccess.SIGNED_OUT
        player?.requiresWebSession != false && access() == Access.SIGN_IN -> SpotifyWatchAccess.SIGNED_OUT
        !selection.song.playable -> SpotifyWatchAccess.UNAVAILABLE
        player == null -> SpotifyWatchAccess.NO_PROVIDER
        watch.active.value?.let { selection.queue == null || !watch.queue.owns(it.id) } == true -> SpotifyWatchAccess.BUSY
        player.canStart(selection.song.id, selection.account) -> SpotifyWatchAccess.READY
        else -> SpotifyWatchAccess.NOT_AUTHORIZED
    }

    private var startingOnWatch = false

    suspend fun requestOnWatch(
        selection: SpotifySelection, replacing: Long? = null, current: () -> Boolean
    ): WatchStartResult {
        currentCoroutineContext().ensureActive()
        val sdk = player ?: return WatchStartResult.Rejected
        val epoch = watch.remoteEpoch
        if (startingOnWatch || (epoch == null && replacing == null)) return WatchStartResult.Busy
        fun sameOwner() = if (replacing == null) epoch == watch.remoteEpoch
            else watch.active.value?.id == replacing && watch.queue.canReplace(replacing)
        fun valid() = current() && sameOwner() && selection.account == generation()
        if (!valid()) return WatchStartResult.Changed
        startingOnWatch = true
        try {
            if (watchAccess(selection) != SpotifyWatchAccess.READY) return WatchStartResult.Rejected
            if (!valid()) return WatchStartResult.Changed
            val result = sdk.requestStart(selection.song.id, selection.account) {
                // A connection can outlive the chooser or even a whole other local session.
                valid() && watchAccess(selection) == SpotifyWatchAccess.READY && valid()
            }
            currentCoroutineContext().ensureActive()
            return if (selection.account == generation()) result else WatchStartResult.Changed
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            currentCoroutineContext().ensureActive()
            return if (selection.account == generation() && current()) WatchStartResult.Disconnected
            else WatchStartResult.Changed
        } finally {
            startingOnWatch = false
        }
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
        val owner = selection.binding
        fun valid() = !startingOnWatch && current() && epoch == watch.remoteEpoch &&
            selection.account == generation() && when (owner.origin) {
                LibraryOrigin.WEB -> owner.generation == selection.account && access() == Access.GRANTED
                LibraryOrigin.LOCAL -> owner.generation == localGeneration()
            }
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

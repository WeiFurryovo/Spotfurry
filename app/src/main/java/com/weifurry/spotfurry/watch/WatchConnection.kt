package com.weifurry.spotfurry.watch

import android.app.Service
import android.os.SystemClock
import com.weifurry.spotfurry.data.spotify.CONTROL_PLAYBACK
import com.weifurry.spotfurry.data.spotify.SpotifyApiException
import com.weifurry.spotfurry.data.spotify.SpotifyPlaybackClient
import com.weifurry.spotfurry.data.spotify.SpotifySession
import com.weifurry.spotfurry.data.spotify.SpotifyTokenStore
import com.weifurry.spotfurry.data.spotify.WEB_STREAMING
import com.weifurry.spotfurry.data.spotify.spotifyHint
import com.weifurry.spotfurry.playback.RemoteDevice
import com.weifurry.spotfurry.playback.WatchSource
import com.weifurry.spotfurry.playback.WatchTrack
import com.weifurry.spotfurry.playback.watchPlayback
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONObject

internal class WatchConnection(
    private val service: Service,
    initial: WatchStatus,
    private val publish: (WatchStatus) -> Unit,
    private val stopped: (WatchConnection, WatchStatus?) -> Unit
) {
    var status = initial
        private set
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val account = SpotifySession(SpotifyTokenStore(service))
    private val api = SpotifyPlaybackClient()
    private val publisher = watchPlayback.Publisher(WatchSource.SPOTIFY, stop = { finish() }, pause = {
        if (status.allows(WatchAction.PAUSE)) control(WatchAction.PAUSE, 0L) else finish()
    })
    private val audio = WatchAudio(service, ::finish)
    private var media: WatchMedia? = null
    private var browser: WatchBrowser? = null
    val activationTab get() = browser?.tab
    private var target: RemoteDevice? = null
    private var accepted = false
    private var fetchingToken = false
    private var closed = false
    private var stageSince = SystemClock.elapsedRealtime()
    private var lastMotion = stageSince
    private var lastSnapshot = 0L
    private var lastCommand = 0L
    private var inactiveSince = 0L
    private var lastWake = 0L

    fun start() {
        try {
            media = WatchMedia(service, scope, ::control)
            media?.render(status)
            if (watchPlayback.remoteEpoch != status.request.epoch || !isCurrent()) return finish()
            if (account.watchAccess() != WatchAccess.GRANTED) return finish(browserIssue("authentication_error"))
            if (!audio.available()) return finish(WatchIssue("W-OUTPUT", "请连接蓝牙耳机或检查媒体输出设置。"))
            audio.observe()
            update(status)
            scope.launch { account.accountChanges.collect { if (it != status.request.account) finish() } }
            if (closed) return
            scope.launch { monitor() }
            browser = WatchBrowser(service, scope,
                opening = { update(status.copy(stage = WatchStage.PAGE)) },
                mediaActive = { playing ->
                    if (!closed && target != null) update(status.copy(mediaActive = playing))
                },
                event = ::onEvent,
                failed = { finish(browserIssue(it)) }
            )
            browser?.open()
        } catch (_: LinkageError) {
            finish(WatchIssue("W-ABI", "浏览器内核未能加载，请确认安装包与手表架构匹配。"))
        } catch (_: Exception) {
            finish(WatchIssue("W-START", "系统无法启动播放器，请退出其他应用后重试。"))
        }
    }

    private fun isCurrent() = !closed && account.accountGeneration() == status.request.account

    private fun update(next: WatchStatus) {
        if (!isCurrent()) return finish()
        if (next.stage != status.stage || next.request !== status.request) stageSince = SystemClock.elapsedRealtime()
        status = next
        publish(next)
        publisher.update(WatchTrack(next.phase, next.song.name, next.song.artists, next.position, next.duration))
        media?.render(next)
    }

    private fun onEvent(message: JSONObject) {
        if (!isCurrent()) return finish()
        when (message.optString("type")) {
            "available" -> if (status.stage == WatchStage.PAGE) update(status.copy(stage = WatchStage.TAP))
            "activate" -> if (status.stage == WatchStage.TAP) update(status.copy(stage = WatchStage.CONNECTING))
            "cancel" -> finish()
            "token" -> token()
            "error" -> finish(browserIssue(message.optString("reason")))
            "ready" -> {
                val id = message.optString("device", "")
                if (!DEVICE.matches(id)) return finish(browserIssue("state"))
                if (target?.id == id) return
                if (status.stage != WatchStage.CONNECTING || target != null) return finish(browserIssue("offline"))
                target = RemoteDevice(id, "Spotfurry · Watch")
                beginTrack(status.request)
            }
            "state" -> if (accepted) receive(message)
            "inactive" -> if (accepted && status.frame != null && inactiveSince == 0L) inactiveSince = SystemClock.elapsedRealtime()
        }
    }

    private fun token() {
        if (fetchingToken || (status.stage != WatchStage.CONNECTING && target == null)) return
        fetchingToken = true
        scope.launch {
            val grant = account.authorized(WEB_STREAMING) { access -> Result.success(access) }
            fetchingToken = false
            if (!isCurrent()) return@launch finish()
            val value = grant.getOrElse { return@launch finish(WatchIssue("W-AUTH", it.spotifyHint())) }
            if (account.watchAccess() != WatchAccess.GRANTED) return@launch finish(browserIssue("authentication_error"))
            browser?.send("token", value)
        }
    }

    fun select(request: WatchRequest): Boolean {
        if (!isCurrent() || request.account != status.request.account || !status.transport || target == null) return false
        beginTrack(request)
        return true
    }

    private fun beginTrack(request: WatchRequest) {
        val device = target ?: return
        if (!audio.acquire()) return
        accepted = false
        inactiveSince = 0L
        lastWake = SystemClock.elapsedRealtime()
        update(WatchStatus(request, WatchStage.STARTING, mediaActive = status.mediaActive))
        browser?.send("starting")
        val uris = request.songs.map { checkNotNull(it.remoteUri) }
        scope.launch {
            fun valid() = isCurrent() && status.request === request && target === device && audio.available()
            suspend fun send() = account.authorized(CONTROL_PLAYBACK) { access ->
                if (!valid()) Result.failure(IllegalStateException("CANCELLED"))
                else api.playTracks(access, uris, device)
            }
            var result = send()
            if ((result.exceptionOrNull() as? SpotifyApiException)?.statusCode == 404) {
                delay(1_200L)
                if (!valid()) return@launch finish()
                result = send()
            }
            if (!valid()) return@launch finish()
            result.exceptionOrNull()?.let { error ->
                val code = (error as? SpotifyApiException)?.statusCode
                val hint = if (code == 404) "Spotify 还未识别这台手表，请重试。" else error.spotifyHint()
                return@launch finish(WatchIssue(if (code == null) "W-API" else "W-$code", hint))
            }
            accepted = true
            lastMotion = SystemClock.elapsedRealtime()
            update(status.copy(stage = WatchStage.BUFFERING))
            browser?.send("buffering")
            browser?.send("snapshot")
        }
    }

    private fun receive(message: JSONObject) {
        val frame = try {
            WatchFrame(message.getString("uri"), message.optString("linked"),
                message.getLong("position"), message.getLong("duration"), message.getBoolean("paused"),
                message.getBoolean("loading"), message.getBoolean("previous"), message.getBoolean("next"),
                message.getBoolean("seek"), message.getBoolean("pause"), message.getBoolean("resume"))
        } catch (_: Exception) {
            return finish(browserIssue("state"))
        }
        val next = status.advance(frame)
        if (next == null) {
            if (status.frame != null && inactiveSince == 0L) inactiveSince = SystemClock.elapsedRealtime()
            return
        }
        inactiveSince = 0L
        if (status.frame?.uri != frame.uri || frame.position != status.position || frame.paused != status.frame?.paused) {
            lastMotion = SystemClock.elapsedRealtime()
        }
        if (next.stage == WatchStage.PAUSED && status.stage != WatchStage.PAUSED) audio.releaseFocus()
        else if (next.stage != WatchStage.PAUSED && status.stage == WatchStage.PAUSED) {
            if (!audio.acquire()) return
            lastWake = SystemClock.elapsedRealtime()
        }
        if (next != status) update(next)
    }

    fun control(action: WatchAction, position: Long) {
        if (action == WatchAction.STOP || !isCurrent()) return finish()
        if (!status.allows(action)) return
        val time = SystemClock.elapsedRealtime()
        if (action != WatchAction.PAUSE && time - lastCommand < 400L) return
        lastCommand = time
        when (action) {
            WatchAction.RESUME -> if (audio.acquire()) {
                lastWake = time
                browser?.send("resume")
            }
            WatchAction.PAUSE -> browser?.send("pause")
            WatchAction.PREVIOUS -> if (status.position > 3_000L && status.allows(WatchAction.SEEK)) {
                browser?.send("seek", position = 0L)
            } else browser?.send("previous")
            WatchAction.NEXT -> browser?.send("next")
            WatchAction.SEEK -> browser?.send("seek", position = position.coerceIn(0L, status.duration - 1L))
            WatchAction.STOP -> finish()
        }
    }

    private suspend fun monitor() {
        while (scope.isActive) {
            delay(if (audio.interactive) 1_000L else 5_000L)
            if (!isCurrent()) return finish()
            val time = SystemClock.elapsedRealtime()
            val elapsed = time - stageSince
            val issue = when {
                !account.hasSession() -> browserIssue("authentication_error")
                inactiveSince != 0L && time - inactiveSince > 6_000L -> WatchIssue("W-LEFT", "本机播放已结束或已切换设备。")
                status.stage == WatchStage.TAP && elapsed > 120_000L -> WatchIssue("W-TAP", "等待点击超时，请重新开始。")
                status.stage == WatchStage.PAUSED && elapsed > 180_000L -> WatchIssue("W-IDLE", "暂停超过三分钟，已释放播放器。")
                status.stage == WatchStage.LOADING && elapsed > 45_000L -> WatchIssue("W-BOOT", "内置浏览器启动超时，可能内存不足。")
                status.stage == WatchStage.PAGE && elapsed > 45_000L -> browser?.loadingIssue() ?: browserIssue("page")
                status.stage == WatchStage.CONNECTING && elapsed > 35_000L -> browserIssue("connect")
                status.stage == WatchStage.STARTING && elapsed > 35_000L -> WatchIssue("W-API", "手表点播超时，请重试。")
                accepted && status.stage != WatchStage.PAUSED && time - lastMotion > 30_000L ->
                    WatchIssue("W-STALLED", "SDK 未返回持续的本机进度，已停止。请检查网络与受保护媒体。")
                else -> null
            }
            if (issue != null) return finish(issue)
            if (!accepted) continue
            if (status.stage == WatchStage.PLAYING && time - lastMotion > 12_000L) update(status.copy(stage = WatchStage.BUFFERING))
            if (status.stage != WatchStage.PAUSED && time - lastWake > 35_000L) {
                if (!audio.acquire()) return
                lastWake = time
            }
            val interval = when {
                status.stage == WatchStage.PAUSED -> 15_000L
                audio.interactive -> 950L
                else -> 5_000L
            }
            if (time - lastSnapshot >= interval) {
                lastSnapshot = time
                browser?.send("snapshot")
            }
        }
    }

    fun finish(issue: WatchIssue? = null) {
        if (closed) return
        closed = true
        accepted = false
        target = null
        scope.cancel()
        runCatching { browser?.close() }
        browser = null
        runCatching { audio.close() }
        runCatching { media?.close() }
        media = null
        publisher.close()
        val failure = issue?.takeIf { status.request.account == account.accountGeneration() }
            ?.let { status.copy(stage = WatchStage.FAILED, issue = it, frame = null) }
        stopped(this, failure)
    }

    private companion object {
        val DEVICE = Regex("[A-Za-z0-9_-]{1,256}")
    }
}

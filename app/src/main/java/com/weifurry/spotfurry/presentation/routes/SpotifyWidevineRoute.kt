package com.weifurry.spotfurry.presentation.routes

import android.content.ComponentName
import android.os.Bundle
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.LibraryMusic
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.VerifiedUser
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.media3.common.C
import androidx.media3.session.MediaController
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionResult
import androidx.media3.session.SessionToken
import androidx.wear.compose.foundation.lazy.TransformingLazyColumn
import androidx.wear.compose.foundation.lazy.rememberTransformingLazyColumnState
import androidx.wear.compose.material3.EdgeButton
import androidx.wear.compose.material3.EdgeButtonSize
import androidx.wear.compose.material3.ListHeader
import androidx.wear.compose.material3.ListHeaderDefaults
import androidx.wear.compose.material3.ScreenScaffold
import androidx.wear.compose.material3.SurfaceTransformation as surfaceTransformation
import androidx.wear.compose.material3.Text
import androidx.wear.compose.material3.lazy.rememberTransformationSpec
import androidx.wear.compose.material3.lazy.transformedHeight
import com.google.common.util.concurrent.ListenableFuture
import com.weifurry.spotfurry.audio.formatMillisClock
import com.weifurry.spotfurry.presentation.components.BannerTone
import com.weifurry.spotfurry.presentation.components.InfoBanner
import com.weifurry.spotfurry.presentation.components.MenuTile
import com.weifurry.spotfurry.presentation.components.QrPairingCard
import com.weifurry.spotfurry.presentation.components.TileTone
import com.weifurry.spotfurry.presentation.components.TransportCluster
import com.weifurry.spotfurry.spotifynative.WatchDrmProbe
import com.weifurry.spotfurry.spotifynative.WatchDrmReport
import com.weifurry.spotfurry.spotifywidevine.LanPairingEndpoint
import com.weifurry.spotfurry.spotifywidevine.SpotifyWebSessionClient
import com.weifurry.spotfurry.spotifywidevine.SpotifyWidevineAudioService
import com.weifurry.spotfurry.spotifywidevine.SpotifyWidevineAudioService.Companion.toWidevineSnapshotOrNull
import com.weifurry.spotfurry.spotifywidevine.WidevineCredentialStore
import com.weifurry.spotfurry.spotifywidevine.WidevineLanPairingServer
import com.weifurry.spotfurry.spotifywidevine.WidevinePlaybackPhase
import com.weifurry.spotfurry.spotifywidevine.WidevinePlaybackSnapshot
import com.weifurry.spotfurry.spotifywidevine.WidevineTrackItem
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first

internal data class PendingWidevinePlay(
    val items: List<WidevineTrackItem>,
    val startIndex: Int
)

@Composable
internal fun SpotifyWidevineRoute(
    pendingPlay: PendingWidevinePlay?,
    onPendingPlayConsumed: () -> Unit,
    onOpenSpotifyLibrary: () -> Unit,
    onBack: () -> Unit
) {
    val context = LocalContext.current
    val appContext = remember(context) { context.applicationContext }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val mainExecutor = remember(appContext) { ContextCompat.getMainExecutor(appContext) }
    val drmReport = remember { WatchDrmProbe.inspect() }
    val credentialStore = remember(appContext) { WidevineCredentialStore(appContext) }
    val webSessionClient = remember(credentialStore) { SpotifyWebSessionClient(credentialStore) }

    var snapshot by remember {
        mutableStateOf(
            WidevinePlaybackSnapshot(
                paired = credentialStore.hasCredentials(),
                widevineSupported = drmReport.widevineSupported
            )
        )
    }
    var controller by remember { mutableStateOf<MediaController?>(null) }
    var connectionError by remember { mutableStateOf<String?>(null) }
    var commandInFlight by remember { mutableStateOf(false) }
    var reconnectTick by remember { mutableIntStateOf(0) }
    var livePositionMs by remember { mutableLongStateOf(0L) }
    var liveDurationMs by remember { mutableLongStateOf(0L) }

    var pairingRestartTick by remember { mutableIntStateOf(0) }
    var pairingEndpoint by remember { mutableStateOf<LanPairingEndpoint?>(null) }
    var pairingNotice by remember { mutableStateOf<String?>(null) }

    fun sendWidevineCommand(action: String, args: Bundle = Bundle.EMPTY, onDone: (() -> Unit)? = null) {
        val activeController = controller ?: return
        if (commandInFlight && action != SpotifyWidevineAudioService.ACTION_WIDEVINE_SYNC) return
        if (action != SpotifyWidevineAudioService.ACTION_WIDEVINE_SYNC) {
            commandInFlight = true
        }
        val future = activeController.sendCustomCommand(SessionCommand(action, Bundle.EMPTY), args)
        future.addListener(
            {
                if (action != SpotifyWidevineAudioService.ACTION_WIDEVINE_SYNC) {
                    commandInFlight = false
                }
                try {
                    val result = future.get()
                    if (result.resultCode == SessionResult.RESULT_SUCCESS) {
                        result.extras.toWidevineSnapshotOrNull()?.let { snapshot = it }
                    }
                } catch (_: Exception) {
                    activeController.sessionExtras.toWidevineSnapshotOrNull()?.let { snapshot = it }
                }
                onDone?.invoke()
            },
            mainExecutor
        )
    }

    // Bind MediaController only while STARTED so foreground Widevine playback survives screen-off.
    DisposableEffect(lifecycle, appContext, reconnectTick) {
        var controllerFuture: ListenableFuture<MediaController>? = null
        var boundController: MediaController? = null

        fun detachController() {
            boundController = null
            controller = null
            commandInFlight = false
            controllerFuture?.let { MediaController.releaseFuture(it) }
            controllerFuture = null
        }

        fun attachController() {
            if (controllerFuture != null) return
            connectionError = null
            val token =
                SessionToken(
                    appContext,
                    ComponentName(appContext, SpotifyWidevineAudioService::class.java)
                )
            val listener =
                object : MediaController.Listener {
                    override fun onExtrasChanged(controller: MediaController, extras: Bundle) {
                        extras.toWidevineSnapshotOrNull()?.let { snapshot = it }
                    }

                    override fun onDisconnected(controller: MediaController) {
                        if (boundController === controller) {
                            detachController()
                        }
                    }
                }
            val future =
                MediaController.Builder(appContext, token)
                    .setListener(listener)
                    .buildAsync()
            controllerFuture = future
            future.addListener(
                {
                    if (controllerFuture !== future) {
                        MediaController.releaseFuture(future)
                        return@addListener
                    }
                    try {
                        val connected = future.get()
                        boundController = connected
                        controller = connected
                        connected.sessionExtras.toWidevineSnapshotOrNull()?.let { snapshot = it }
                        sendWidevineCommand(SpotifyWidevineAudioService.ACTION_WIDEVINE_SYNC)
                    } catch (_: Exception) {
                        controllerFuture = null
                        controller = null
                        connectionError = "无法连接手表 Widevine 播放服务"
                    }
                },
                mainExecutor
            )
        }

        val observer =
            LifecycleEventObserver { _, event ->
                when (event) {
                    Lifecycle.Event.ON_START -> attachController()
                    Lifecycle.Event.ON_STOP -> detachController()
                    else -> Unit
                }
            }
        lifecycle.addObserver(observer)
        if (lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
            attachController()
        }

        onDispose {
            lifecycle.removeObserver(observer)
            detachController()
        }
    }

    // Host an ephemeral LAN HTTP pairing page ONLY while unpaired and on this screen.
    DisposableEffect(snapshot.paired, pairingRestartTick) {
        if (snapshot.paired) {
            pairingEndpoint = null
            onDispose { }
        } else {
            var server: WidevineLanPairingServer? = null
            try {
                val created =
                    WidevineLanPairingServer { spDcRaw, userAgentRaw ->
                        runCatching {
                            webSessionClient.verifyAndSaveSession(spDcRaw, userAgentRaw)
                            val okMsg =
                                if (drmReport.widevineSupported) {
                                    "sp_dc 与 Web Token 校验成功，已加密存入手表 Keystore"
                                } else {
                                    "sp_dc 与 Web Token 校验成功（当前手表缺 Widevine CDM，可测试协议取流）"
                                }
                            mainExecutor.execute {
                                pairingNotice = null
                                snapshot = snapshot.copy(paired = true, detail = okMsg)
                                sendWidevineCommand(SpotifyWidevineAudioService.ACTION_WIDEVINE_SYNC)
                            }
                            okMsg
                        }.onFailure { err ->
                            mainExecutor.execute {
                                pairingNotice = err.message ?: "sp_dc 校验失败，请重新粘贴"
                            }
                        }
                    }
                val endpoint = created.start()
                server = created
                pairingEndpoint = endpoint
                pairingNotice = null
            } catch (e: Exception) {
                pairingEndpoint = null
                pairingNotice = e.message ?: "无法启动本机局域网配对服务"
            }

            onDispose {
                pairingEndpoint = null
                server?.close()
            }
        }
    }

    // Dispatch pending track/queue tapped from SpotifyLibraryRoute once connected and paired.
    LaunchedEffect(controller, snapshot.paired, pendingPlay) {
        val queued = pendingPlay ?: return@LaunchedEffect
        val activeController = controller ?: return@LaunchedEffect
        if (!snapshot.paired) return@LaunchedEffect
        val args = SpotifyWidevineAudioService.encodeQueueArgs(queued.items, queued.startIndex)
        onPendingPlayConsumed()
        val future =
            activeController.sendCustomCommand(
                SessionCommand(SpotifyWidevineAudioService.ACTION_WIDEVINE_PLAY_QUEUE, Bundle.EMPTY),
                args
            )
        future.addListener(
            {
                try {
                    val result = future.get()
                    if (result.resultCode == SessionResult.RESULT_SUCCESS) {
                        result.extras.toWidevineSnapshotOrNull()?.let { snapshot = it }
                    }
                } catch (_: Exception) {
                    // Service pushes snapshots via sessionExtras.
                }
            },
            mainExecutor
        )
    }

    // Poll real Media3 playback position while RESUMED and playing.
    LaunchedEffect(controller, snapshot.phase) {
        val active = controller ?: return@LaunchedEffect
        if (snapshot.phase != WidevinePlaybackPhase.PLAYING) {
            livePositionMs = snapshot.positionMs
            liveDurationMs = snapshot.durationMs
            return@LaunchedEffect
        }
        while (snapshot.phase == WidevinePlaybackPhase.PLAYING) {
            lifecycle.currentStateFlow.first { it.isAtLeast(Lifecycle.State.RESUMED) }
            livePositionMs = active.currentPosition.coerceAtLeast(0L)
            val dur = active.duration
            if (dur != C.TIME_UNSET && dur > 0L) {
                liveDurationMs = dur
            } else if (snapshot.durationMs > 0L) {
                liveDurationMs = snapshot.durationMs
            }
            delay(500L)
        }
    }

    val listState = rememberTransformingLazyColumnState()
    val transformationSpec = rememberTransformationSpec()

    ScreenScaffold(
        scrollState = listState,
        edgeButton = {
            EdgeButton(
                onClick = onBack,
                buttonSize = EdgeButtonSize.ExtraSmall
            ) {
                Text("返回")
            }
        }
    ) { contentPadding ->
        TransformingLazyColumn(
            state = listState,
            contentPadding = contentPadding
        ) {
            item(key = "wv-header") {
                ListHeader(
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .transformedHeight(this, transformationSpec)
                            .minimumVerticalContentPadding(
                                ListHeaderDefaults.minimumTopListContentPadding
                            ),
                    transformation = surfaceTransformation(transformationSpec)
                ) {
                    Text("Widevine 播放")
                }
            }

            if (connectionError != null) {
                item(key = "wv-conn-error") {
                    InfoBanner(
                        title = "服务未连接",
                        body = connectionError.orEmpty(),
                        tone = BannerTone.ERROR
                    )
                }
                item(key = "wv-reconnect") {
                    MenuTile(
                        title = "重新连接服务",
                        subtitle = "重新绑定 Media3 Widevine 服务",
                        icon = Icons.Filled.Refresh,
                        tone = TileTone.PRIMARY,
                        onClick = { reconnectTick += 1 },
                        transformationSpec = transformationSpec
                    )
                }
                return@TransformingLazyColumn
            }

            val drmBadge = widevineBadge(drmReport)

            if (!snapshot.paired) {
                val endpoint = pairingEndpoint
                if (endpoint != null) {
                    val pendingTitle = pendingPlay?.items?.getOrNull(pendingPlay.startIndex)?.title
                    item(key = "wv-pair-qr") {
                        QrPairingCard(
                            qrContent = endpoint.url,
                            codeLabel = "${endpoint.host}:${endpoint.port}",
                            caption =
                                when {
                                    endpoint.isLoopbackOnly -> "请连 Wi-Fi 或 adb forward"
                                    pendingTitle != null -> "同 Wi-Fi 手机扫码粘贴 sp_dc\n配对后播放：$pendingTitle"
                                    else -> "同 Wi-Fi 手机扫码粘贴 sp_dc\n免费 / Premium 通用"
                                },
                            contentDescription = "局域网 Widevine sp_dc 配对二维码"
                        )
                    }
                }

                if (!drmReport.widevineSupported) {
                    item(key = "wv-no-cdm") {
                        InfoBanner(
                            title = "无系统 Widevine",
                            body = "可导入 sp_dc 测协议取流；本机无法解密出声",
                            tone = BannerTone.WARNING,
                            badge = drmBadge
                        )
                    }
                }

                val statusText = pairingNotice ?: snapshot.detail.takeIf { it.isNotBlank() }
                if (statusText != null) {
                    item(key = "wv-pair-status") {
                        InfoBanner(
                            title = "配对状态",
                            body = statusText,
                            tone = if (isWidevineErrorStatus(statusText)) BannerTone.ERROR else BannerTone.NEUTRAL,
                            badge = if (drmReport.widevineSupported) drmBadge else null
                        )
                    }
                }

                item(key = "wv-pair-refresh") {
                    MenuTile(
                        title = "刷新局域网二维码",
                        subtitle = "更新 IP 与一次性令牌",
                        icon = Icons.Filled.Refresh,
                        tone = TileTone.SUBTLE,
                        onClick = { pairingRestartTick += 1 },
                        transformationSpec = transformationSpec
                    )
                }
                return@TransformingLazyColumn
            }

            item(key = "wv-status") {
                val pos = if (snapshot.phase == WidevinePlaybackPhase.PLAYING) livePositionMs else snapshot.positionMs
                val dur =
                    if (snapshot.phase == WidevinePlaybackPhase.PLAYING && liveDurationMs > 0L) {
                        liveDurationMs
                    } else {
                        snapshot.durationMs
                    }
                val statusTone =
                    when {
                        snapshot.phase == WidevinePlaybackPhase.PLAYING -> BannerTone.SUCCESS
                        snapshot.phase == WidevinePlaybackPhase.ERROR -> BannerTone.ERROR
                        !drmReport.widevineSupported && !snapshot.hasTrack -> BannerTone.WARNING
                        else -> BannerTone.NEUTRAL
                    }
                InfoBanner(
                    title = if (snapshot.hasTrack) snapshot.title else "已导入 sp_dc · 待选歌",
                    body = widevineStatusBody(snapshot, pos, dur, controller != null),
                    tone = statusTone,
                    badge =
                        if (snapshot.hasTrack || snapshot.phase != WidevinePlaybackPhase.IDLE) {
                            snapshot.phase.label
                        } else {
                            drmBadge
                        }
                )
            }

            if (snapshot.hasTrack || snapshot.active) {
                val isActiveTransport =
                    snapshot.phase == WidevinePlaybackPhase.PLAYING ||
                        snapshot.phase == WidevinePlaybackPhase.BUFFERING ||
                        snapshot.phase == WidevinePlaybackPhase.RESOLVING
                item(key = "wv-transport") {
                    TransportCluster(
                        isPlaying = isActiveTransport,
                        canPrevious = snapshot.hasPrevious,
                        canNext = snapshot.hasNext,
                        onPrevious = { sendWidevineCommand(SpotifyWidevineAudioService.ACTION_WIDEVINE_PREVIOUS) },
                        onPlayPause = {
                            when (snapshot.phase) {
                                WidevinePlaybackPhase.PLAYING,
                                WidevinePlaybackPhase.BUFFERING,
                                WidevinePlaybackPhase.RESOLVING ->
                                    sendWidevineCommand(SpotifyWidevineAudioService.ACTION_WIDEVINE_PAUSE)
                                WidevinePlaybackPhase.PAUSED ->
                                    sendWidevineCommand(SpotifyWidevineAudioService.ACTION_WIDEVINE_RESUME)
                                else ->
                                    if (snapshot.hasTrack) {
                                        sendWidevineCommand(SpotifyWidevineAudioService.ACTION_WIDEVINE_REPLAY)
                                    }
                            }
                        },
                        onNext = { sendWidevineCommand(SpotifyWidevineAudioService.ACTION_WIDEVINE_NEXT) }
                    )
                }
            }

            item(key = "wv-pick-library") {
                MenuTile(
                    title = "去 Spotify 音乐库选歌",
                    subtitle = "挑选曲目走 Widevine 播放",
                    icon = Icons.Filled.LibraryMusic,
                    tone = TileTone.PRIMARY,
                    onClick = onOpenSpotifyLibrary,
                    transformationSpec = transformationSpec
                )
            }

            item(key = "wv-probe-protocol") {
                MenuTile(
                    title = if (commandInFlight) "正在检测协议…" else "测试 sp_dc 与取流",
                    subtitle = "验证 Web Token、HLS 与 CDN",
                    icon = Icons.Filled.VerifiedUser,
                    tone = TileTone.INFO,
                    onClick = {
                        sendWidevineCommand(SpotifyWidevineAudioService.ACTION_WIDEVINE_PROBE_PROTOCOL)
                    },
                    transformationSpec = transformationSpec
                )
            }

            if (snapshot.active) {
                item(key = "wv-stop") {
                    MenuTile(
                        title = "停止播放",
                        subtitle = "结束会话并清除通知",
                        icon = Icons.Filled.Stop,
                        tone = TileTone.DANGER,
                        onClick = { sendWidevineCommand(SpotifyWidevineAudioService.ACTION_WIDEVINE_STOP) },
                        transformationSpec = transformationSpec
                    )
                }
            }

            item(key = "wv-clear-auth") {
                MenuTile(
                    title = "清除 Widevine 凭证",
                    subtitle = "仅清除 sp_dc，不影响其他登录",
                    icon = Icons.Filled.DeleteOutline,
                    tone = TileTone.DANGER,
                    onClick = {
                        pairingNotice = null
                        sendWidevineCommand(SpotifyWidevineAudioService.ACTION_WIDEVINE_CLEAR_AUTH)
                    },
                    transformationSpec = transformationSpec
                )
            }
        }
    }
}

private fun widevineBadge(drmReport: WatchDrmReport): String =
    if (drmReport.widevineSupported) {
        val level = drmReport.securityLevel?.takeIf { it.isNotBlank() }
        if (level != null) "Widevine $level" else "Widevine"
    } else {
        "无 Widevine"
    }

private fun isWidevineErrorStatus(text: String): Boolean =
    text.contains("失败") ||
        text.contains("错误") ||
        text.contains("无法") ||
        text.contains("失效") ||
        text.contains("过期") ||
        text.contains("error", ignoreCase = true)

private fun widevineStatusBody(
    snapshot: WidevinePlaybackSnapshot,
    positionMs: Long,
    durationMs: Long,
    connected: Boolean
): String {
    if (!connected) return "正在连接手表 Widevine 服务…"
    val lines = mutableListOf<String>()
    if (snapshot.hasTrack) {
        val pos = formatMillisClock(positionMs)
        val dur = if (durationMs > 0L) formatMillisClock(durationMs) else "--:--"
        val queueSuffix =
            if (snapshot.queueSize > 1 && snapshot.queueIndex >= 0) {
                " · ${snapshot.queueIndex + 1}/${snapshot.queueSize}"
            } else {
                ""
            }
        val artistPrefix = if (snapshot.artist.isNotBlank()) "${snapshot.artist} · " else ""
        lines += "$artistPrefix$pos / $dur$queueSuffix"
    } else if (snapshot.artist.isNotBlank()) {
        lines += snapshot.artist
    }
    if (snapshot.detail.isNotBlank()) {
        lines += snapshot.detail
    } else if (!snapshot.hasTrack) {
        lines += "已保存 sp_dc，去音乐库选歌或测试协议"
    }
    return lines.joinToString("\n")
}

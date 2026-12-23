package com.weifurry.spotfurry.presentation.routes

import android.content.ComponentName
import android.os.Bundle
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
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
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.material3.ScreenScaffold
import androidx.wear.compose.material3.SurfaceTransformation as surfaceTransformation
import androidx.wear.compose.material3.Text
import androidx.wear.compose.material3.lazy.rememberTransformationSpec
import androidx.wear.compose.material3.lazy.transformedHeight
import com.google.common.util.concurrent.ListenableFuture
import com.weifurry.spotfurry.audio.formatMillisClock
import com.weifurry.spotfurry.presentation.components.ActionRowButton
import com.weifurry.spotfurry.presentation.components.QrCodeImage
import com.weifurry.spotfurry.presentation.components.TrackCard
import com.weifurry.spotfurry.spotifynative.WatchDrmProbe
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
                    Text("Spotify Widevine")
                }
            }

            item(key = "wv-drm-probe") {
                TrackCard(
                    title = "Widevine 硬件检测",
                    body = drmReport.summary(),
                    transformationSpec = transformationSpec
                )
            }

            if (connectionError != null) {
                item(key = "wv-conn-error") {
                    TrackCard(
                        title = "服务未连接",
                        body = connectionError.orEmpty(),
                        transformationSpec = transformationSpec
                    )
                }
                item(key = "wv-reconnect") {
                    ActionRowButton(
                        label = "重新连接服务",
                        detail = "重新绑定 Media3 Widevine 服务",
                        onClick = { reconnectTick += 1 },
                        transformationSpec = transformationSpec
                    )
                }
                return@TransformingLazyColumn
            }

            if (!snapshot.paired) {
                item(key = "wv-pair-intro") {
                    TrackCard(
                        title = "导入 open.spotify.com sp_dc",
                        body =
                            buildString {
                                append("免费 / Premium 账号通用；零外部服务器、无手表 WebView，仅在本机局域网临时配对，完成后加密存入 Keystore。")
                                if (!drmReport.widevineSupported) {
                                    append("\n提示：当前手表缺少系统 Widevine CDM，导入后可测协议取流，实际解密出声需在带 Widevine 的手表/手机/模拟器。")
                                }
                                if (pendingPlay != null) {
                                    val first = pendingPlay.items.getOrNull(pendingPlay.startIndex)
                                    if (first != null) {
                                        append("\n配对后将立即播放：${first.title}")
                                    }
                                }
                            },
                        transformationSpec = transformationSpec
                    )
                }

                val endpoint = pairingEndpoint
                if (endpoint != null) {
                    item(key = "wv-pair-qr") {
                        Column(
                            modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Box(
                                modifier =
                                    Modifier
                                        .clip(RoundedCornerShape(10.dp))
                                        .background(Color.White)
                                        .padding(6.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                QrCodeImage(
                                    content = endpoint.url,
                                    contentDescription = "局域网 Widevine sp_dc 配对二维码",
                                    modifier = Modifier.size(122.dp)
                                )
                            }
                            Text(
                                text = "http://${endpoint.host}:${endpoint.port}",
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Bold,
                                color = MaterialTheme.colorScheme.primary,
                                textAlign = TextAlign.Center
                            )
                            Text(
                                text =
                                    if (endpoint.isLoopbackOnly) {
                                        "未检测到局域网 Wi-Fi IP，请连接 Wi-Fi 或用 adb forward tcp:${endpoint.port} tcp:${endpoint.port}"
                                    } else {
                                        "手机与手表连同一 Wi-Fi，扫码在手机浏览器粘贴 sp_dc"
                                    },
                                style = MaterialTheme.typography.bodySmall,
                                textAlign = TextAlign.Center
                            )
                        }
                    }
                }

                val statusText = pairingNotice ?: snapshot.detail.takeIf { it.isNotBlank() }
                if (statusText != null) {
                    item(key = "wv-pair-status") {
                        TrackCard(
                            title = "配对状态",
                            body = statusText,
                            transformationSpec = transformationSpec
                        )
                    }
                }

                item(key = "wv-pair-refresh") {
                    ActionRowButton(
                        label = "刷新局域网二维码",
                        detail = "重新检测手表 Wi-Fi 地址并重置一次性令牌",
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
                TrackCard(
                    title =
                        if (snapshot.hasTrack) {
                            "${snapshot.title} · ${snapshot.phase.label}"
                        } else {
                            snapshot.phase.label
                        },
                    body = widevineStatusBody(snapshot, pos, dur, controller != null),
                    transformationSpec = transformationSpec
                )
            }

            when (snapshot.phase) {
                WidevinePlaybackPhase.PLAYING,
                WidevinePlaybackPhase.BUFFERING,
                WidevinePlaybackPhase.RESOLVING -> {
                    item(key = "wv-pause") {
                        ActionRowButton(
                            label = "暂停 Widevine 播放",
                            detail = snapshot.title.ifBlank { "暂停当前 Spotify 曲目" },
                            onClick = { sendWidevineCommand(SpotifyWidevineAudioService.ACTION_WIDEVINE_PAUSE) },
                            transformationSpec = transformationSpec
                        )
                    }
                }
                WidevinePlaybackPhase.PAUSED -> {
                    item(key = "wv-resume") {
                        ActionRowButton(
                            label = "继续 Widevine 播放",
                            detail = "从 ${formatMillisClock(snapshot.positionMs)} 继续",
                            onClick = { sendWidevineCommand(SpotifyWidevineAudioService.ACTION_WIDEVINE_RESUME) },
                            transformationSpec = transformationSpec
                        )
                    }
                }
                else -> {
                    if (snapshot.hasTrack) {
                        item(key = "wv-replay") {
                            ActionRowButton(
                                label = "重新 Widevine 播放",
                                detail = "${snapshot.title} · 需直连蓝牙耳机",
                                onClick = { sendWidevineCommand(SpotifyWidevineAudioService.ACTION_WIDEVINE_REPLAY) },
                                transformationSpec = transformationSpec
                            )
                        }
                    }
                }
            }

            if (snapshot.hasNext) {
                item(key = "wv-next") {
                    ActionRowButton(
                        label = "下一首",
                        detail = "队列 ${snapshot.queueIndex + 2} / ${snapshot.queueSize}",
                        onClick = { sendWidevineCommand(SpotifyWidevineAudioService.ACTION_WIDEVINE_NEXT) },
                        transformationSpec = transformationSpec
                    )
                }
            }

            if (snapshot.hasPrevious) {
                item(key = "wv-prev") {
                    ActionRowButton(
                        label = "上一首",
                        detail = "队列 ${snapshot.queueIndex} / ${snapshot.queueSize}",
                        onClick = { sendWidevineCommand(SpotifyWidevineAudioService.ACTION_WIDEVINE_PREVIOUS) },
                        transformationSpec = transformationSpec
                    )
                }
            }

            if (snapshot.active) {
                item(key = "wv-stop") {
                    ActionRowButton(
                        label = "停止 Widevine 播放",
                        detail = "结束播放并清除通知",
                        onClick = { sendWidevineCommand(SpotifyWidevineAudioService.ACTION_WIDEVINE_STOP) },
                        transformationSpec = transformationSpec
                    )
                }
            }

            item(key = "wv-pick-library") {
                ActionRowButton(
                    label = "去 Spotify 音乐库选歌",
                    detail = "在歌曲详情点击「手表 Widevine 播放」",
                    onClick = onOpenSpotifyLibrary,
                    transformationSpec = transformationSpec
                )
            }

            item(key = "wv-probe-protocol") {
                ActionRowButton(
                    label = if (commandInFlight) "正在检测协议…" else "测试 sp_dc 与取流",
                    detail = "验证 Web Token、track-playback、HLS 与 CDN",
                    onClick = {
                        sendWidevineCommand(SpotifyWidevineAudioService.ACTION_WIDEVINE_PROBE_PROTOCOL)
                    },
                    transformationSpec = transformationSpec
                )
            }

            item(key = "wv-clear-auth") {
                ActionRowButton(
                    label = "清除 Widevine 凭证",
                    detail = "仅清除 sp_dc，不影响遥控和 librespot 登录",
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

private fun widevineStatusBody(
    snapshot: WidevinePlaybackSnapshot,
    positionMs: Long,
    durationMs: Long,
    connected: Boolean
): String {
    if (!connected) return "正在连接手表 Widevine 播放服务…"
    val lines = mutableListOf<String>()
    if (snapshot.artist.isNotBlank()) {
        lines += snapshot.artist
    }
    if (snapshot.hasTrack) {
        val pos = formatMillisClock(positionMs)
        val dur = if (durationMs > 0L) formatMillisClock(durationMs) else "--:--"
        val queueSuffix =
            if (snapshot.queueSize > 1 && snapshot.queueIndex >= 0) {
                " · ${snapshot.queueIndex + 1}/${snapshot.queueSize}"
            } else {
                ""
            }
        lines += "进度 $pos / $dur$queueSuffix"
    }
    if (snapshot.detail.isNotBlank()) {
        lines += snapshot.detail
    } else if (!snapshot.hasTrack) {
        lines += "已保存 sp_dc 凭证；请到 Spotify 音乐库选歌，或点击下方「测试 sp_dc 与取流」。"
    }
    return lines.joinToString("\n")
}

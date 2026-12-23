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
import com.weifurry.spotfurry.spotifynative.AccountProductCheck
import com.weifurry.spotfurry.spotifynative.DevicePollOutcome
import com.weifurry.spotfurry.spotifynative.LibrespotBridge
import com.weifurry.spotfurry.spotifynative.NativePlaybackPhase
import com.weifurry.spotfurry.spotifynative.NativePlaybackSnapshot
import com.weifurry.spotfurry.spotifynative.NativeTrackItem
import com.weifurry.spotfurry.spotifynative.SpotifyDeviceAuthClient
import com.weifurry.spotfurry.spotifynative.SpotifyDeviceAuthSession
import com.weifurry.spotfurry.spotifynative.SpotifyNativeAudioService
import com.weifurry.spotfurry.spotifynative.SpotifyNativeAudioService.Companion.toNativeSnapshotOrNull
import com.weifurry.spotfurry.spotifynative.WatchDrmProbe
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first

internal data class PendingNativePlay(
    val items: List<NativeTrackItem>,
    val startIndex: Int
)

@Composable
internal fun SpotifyNativeRoute(
    pendingPlay: PendingNativePlay?,
    onPendingPlayConsumed: () -> Unit,
    onOpenSpotifyLibrary: () -> Unit,
    onBack: () -> Unit
) {
    val context = LocalContext.current
    val appContext = remember(context) { context.applicationContext }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val mainExecutor = remember(appContext) { ContextCompat.getMainExecutor(appContext) }
    val deviceAuthClient = remember { SpotifyDeviceAuthClient() }
    val drmReport = remember { WatchDrmProbe.inspect() }

    var snapshot by remember { mutableStateOf(NativePlaybackSnapshot()) }
    var controller by remember { mutableStateOf<MediaController?>(null) }
    var connectionError by remember { mutableStateOf<String?>(null) }
    var commandInFlight by remember { mutableStateOf(false) }
    var reconnectTick by remember { mutableIntStateOf(0) }

    var authAttempt by remember { mutableIntStateOf(0) }
    var deviceSession by remember(authAttempt) { mutableStateOf<SpotifyDeviceAuthSession?>(null) }
    var authorizedToken by remember(authAttempt) { mutableStateOf<String?>(null) }
    var authStatus by remember(authAttempt) { mutableStateOf<String?>(null) }
    var pairingWithCore by remember(authAttempt) { mutableStateOf(false) }

    fun sendNativeCommand(action: String, args: Bundle = Bundle.EMPTY, onDone: (() -> Unit)? = null) {
        val activeController = controller ?: return
        if (commandInFlight && action != SpotifyNativeAudioService.ACTION_NATIVE_SYNC) return
        if (action != SpotifyNativeAudioService.ACTION_NATIVE_SYNC) {
            commandInFlight = true
        }
        val future = activeController.sendCustomCommand(SessionCommand(action, Bundle.EMPTY), args)
        future.addListener(
            {
                if (action != SpotifyNativeAudioService.ACTION_NATIVE_SYNC) {
                    commandInFlight = false
                }
                try {
                    val result = future.get()
                    if (result.resultCode == SessionResult.RESULT_SUCCESS) {
                        result.extras.toNativeSnapshotOrNull()?.let { snapshot = it }
                    }
                } catch (_: Exception) {
                    activeController.sessionExtras.toNativeSnapshotOrNull()?.let { snapshot = it }
                }
                onDone?.invoke()
            },
            mainExecutor
        )
    }

    // Bind MediaController only while STARTED so returning to watch face or screen off
    // keeps foreground playback running inside SpotifyNativeAudioService uninterrupted.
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
                    ComponentName(appContext, SpotifyNativeAudioService::class.java)
                )
            val listener =
                object : MediaController.Listener {
                    override fun onExtrasChanged(controller: MediaController, extras: Bundle) {
                        extras.toNativeSnapshotOrNull()?.let { snapshot = it }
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
                        connected.sessionExtras.toNativeSnapshotOrNull()?.let { snapshot = it }
                        sendNativeCommand(SpotifyNativeAudioService.ACTION_NATIVE_SYNC)
                    } catch (_: Exception) {
                        controllerFuture = null
                        controller = null
                        connectionError = "无法连接手表本机 Spotify 播放服务"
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

    // Once connected and paired, dispatch any pending track/queue tapped from SpotifyLibraryRoute.
    LaunchedEffect(controller, snapshot.paired, pendingPlay) {
        val queued = pendingPlay ?: return@LaunchedEffect
        val activeController = controller ?: return@LaunchedEffect
        if (!snapshot.paired) return@LaunchedEffect
        val args = SpotifyNativeAudioService.encodeQueueArgs(queued.items, queued.startIndex)
        onPendingPlayConsumed()
        val future =
            activeController.sendCustomCommand(
                SessionCommand(SpotifyNativeAudioService.ACTION_NATIVE_PLAY_QUEUE, Bundle.EMPTY),
                args
            )
        future.addListener(
            {
                try {
                    val result = future.get()
                    if (result.resultCode == SessionResult.RESULT_SUCCESS) {
                        result.extras.toNativeSnapshotOrNull()?.let { snapshot = it }
                    }
                } catch (_: Exception) {
                    // Service pushes state updates via sessionExtras.
                }
            },
            mainExecutor
        )
    }

    // Request an RFC 8628 device code automatically when unpaired and native library is available.
    LaunchedEffect(controller, snapshot.paired, authAttempt) {
        if (controller == null || snapshot.paired || !LibrespotBridge.isAvailable) return@LaunchedEffect
        if (deviceSession != null || authorizedToken != null || pairingWithCore || authStatus != null) {
            return@LaunchedEffect
        }
        lifecycle.currentStateFlow.first { it.isAtLeast(Lifecycle.State.STARTED) }
        authStatus = "正在向 Spotify 申请设备配对码…"
        val result = deviceAuthClient.startAuthorization()
        currentCoroutineContext().ensureActive()
        result
            .onSuccess { created ->
                deviceSession = created
                authStatus = null
            }
            .onFailure { err ->
                authStatus = err.message ?: "无法申请设备配对码"
            }
    }

    // Poll Spotify token endpoint while RESUMED until approved, denied or expired.
    val activeAuthSession = deviceSession
    LaunchedEffect(controller, snapshot.paired, activeAuthSession) {
        if (controller == null || snapshot.paired) return@LaunchedEffect
        val session = activeAuthSession ?: return@LaunchedEffect

        var intervalMs = session.intervalSeconds.coerceAtLeast(5) * 1_000L
        while (!snapshot.paired) {
            lifecycle.currentStateFlow.first { it.isAtLeast(Lifecycle.State.RESUMED) }
            val remaining = session.expiresAtMs - System.currentTimeMillis()
            if (remaining <= 0L) {
                deviceSession = null
                authStatus = "配对码已过期，请刷新重新生成"
                break
            }
            delay(minOf(intervalMs, remaining))
            currentCoroutineContext().ensureActive()
            if (!lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) continue
            if (System.currentTimeMillis() >= session.expiresAtMs) continue

            when (val outcome = deviceAuthClient.pollToken(session.deviceCode)) {
                is DevicePollOutcome.Pending -> Unit
                is DevicePollOutcome.SlowDown -> intervalMs = (intervalMs + 5_000L).coerceAtMost(30_000L)
                is DevicePollOutcome.Denied -> {
                    deviceSession = null
                    authStatus = "手机端已取消授权，请刷新重试"
                    break
                }
                is DevicePollOutcome.Expired -> {
                    deviceSession = null
                    authStatus = "配对码已过期，请刷新重试"
                    break
                }
                is DevicePollOutcome.Failed -> {
                    authStatus = outcome.message
                }
                is DevicePollOutcome.Authorized -> {
                    // Hand off to the dedicated verification effect so toggling pairingWithCore
                    // or clearing deviceSession can never cancel the in-flight check.
                    deviceSession = null
                    authorizedToken = outcome.accessToken
                    break
                }
            }
        }
    }

    // Verify account subscription and connect librespot in a dedicated non-self-canceling effect.
    val pendingToken = authorizedToken
    LaunchedEffect(controller, pendingToken) {
        val activeController = controller ?: return@LaunchedEffect
        val token = pendingToken ?: return@LaunchedEffect
        if (snapshot.paired) {
            authorizedToken = null
            return@LaunchedEffect
        }

        pairingWithCore = true
        authStatus = "已拿到授权，正在校验账号订阅类型…"
        try {
            when (val check = deviceAuthClient.checkAccountProduct(token)) {
                is AccountProductCheck.NonPremium -> {
                    pairingWithCore = false
                    authorizedToken = null
                    authStatus =
                        "当前账号为免费账号（${check.product}），librespot 仅支持 Spotify Premium，已安全拦截避免闪退。"
                    return@LaunchedEffect
                }
                is AccountProductCheck.Failed -> {
                    pairingWithCore = false
                    authorizedToken = null
                    authStatus = check.message
                    return@LaunchedEffect
                }
                AccountProductCheck.Premium -> {
                    authStatus = "已确认 Premium，正在连接 Spotify 保存本机凭证…"
                }
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            pairingWithCore = false
            throw e
        }

        val pairArgs =
            Bundle().apply {
                putString(SpotifyNativeAudioService.EXTRA_ACCESS_TOKEN, token)
            }
        val pairFuture =
            activeController.sendCustomCommand(
                SessionCommand(
                    SpotifyNativeAudioService.ACTION_NATIVE_PAIR_TOKEN,
                    Bundle.EMPTY
                ),
                pairArgs
            )
        pairFuture.addListener(
            {
                pairingWithCore = false
                authorizedToken = null
                try {
                    val result = pairFuture.get()
                    val updated = result.extras.toNativeSnapshotOrNull()
                    if (updated != null) {
                        snapshot = updated
                        authStatus =
                            if (updated.paired) {
                                null
                            } else {
                                updated.detail.ifBlank { "保存本机凭证失败，请重试" }
                            }
                    } else {
                        authStatus = "未收到本机 Spotify 服务响应，请重试"
                    }
                } catch (_: Exception) {
                    authStatus = "连接本机 Spotify 服务失败，请重试"
                }
            },
            mainExecutor
        )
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
            item(key = "native-header") {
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
                    Text("Spotify 本机播放")
                }
            }

            item(key = "native-drm-probe") {
                TrackCard(
                    title = "本机 Widevine / 硬件检测",
                    body = drmReport.summary(),
                    transformationSpec = transformationSpec
                )
            }

            if (!LibrespotBridge.isAvailable) {
                item(key = "native-missing-so") {
                    TrackCard(
                        title = "未加载本机播放内核",
                        body = LibrespotBridge.unavailableReason ?: "当前安装包缺少 libspotfurry_librespot.so",
                        transformationSpec = transformationSpec
                    )
                }
                return@TransformingLazyColumn
            }

            if (connectionError != null) {
                item(key = "native-conn-error") {
                    TrackCard(
                        title = "服务未连接",
                        body = connectionError.orEmpty(),
                        transformationSpec = transformationSpec
                    )
                }
                item(key = "native-reconnect") {
                    ActionRowButton(
                        label = "重新连接服务",
                        detail = "重新绑定 Media3 本机 Spotify 服务",
                        onClick = { reconnectTick += 1 },
                        transformationSpec = transformationSpec
                    )
                }
                return@TransformingLazyColumn
            }

            if (!snapshot.paired) {
                item(key = "native-pair-intro") {
                    TrackCard(
                        title = "独立播放首次配对",
                        body =
                            buildString {
                                append("需要 Spotify Premium；零服务器、无 WebView，配对一次后凭证加密存入手表 Keystore。")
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

                val pair = deviceSession
                if (pair != null && !pairingWithCore) {
                    item(key = "native-pair-qr") {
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
                                    content = pair.verificationUriComplete,
                                    contentDescription = "Spotify 本机配对二维码",
                                    modifier = Modifier.size(122.dp)
                                )
                            }
                            Text(
                                text = "配对码：${pair.userCode}",
                                fontSize = 14.sp,
                                fontWeight = FontWeight.Bold,
                                color = MaterialTheme.colorScheme.primary,
                                textAlign = TextAlign.Center
                            )
                            Text(
                                text = "手机扫码或打开 spotify.com/pair 输入短码",
                                style = MaterialTheme.typography.bodySmall,
                                textAlign = TextAlign.Center
                            )
                        }
                    }
                }

                val statusText = authStatus ?: snapshot.detail.takeIf { it.isNotBlank() }
                if (statusText != null) {
                    item(key = "native-pair-status") {
                        TrackCard(
                            title = if (pairingWithCore) "正在完成配对…" else "配对状态",
                            body = statusText,
                            transformationSpec = transformationSpec
                        )
                    }
                }

                item(key = "native-pair-refresh") {
                    ActionRowButton(
                        label = "刷新配对码",
                        detail = "向 Spotify 重新获取设备码与二维码",
                        onClick = {
                            if (!pairingWithCore) {
                                deviceSession = null
                                authorizedToken = null
                                authAttempt += 1
                            }
                        },
                        transformationSpec = transformationSpec
                    )
                }
                return@TransformingLazyColumn
            }

            item(key = "native-status") {
                TrackCard(
                    title =
                        if (snapshot.hasTrack) {
                            "${snapshot.title} · ${snapshot.phase.label}"
                        } else {
                            snapshot.phase.label
                        },
                    body = nativeStatusBody(snapshot, controller != null),
                    transformationSpec = transformationSpec
                )
            }

            when (snapshot.phase) {
                NativePlaybackPhase.PLAYING,
                NativePlaybackPhase.LOADING,
                NativePlaybackPhase.CONNECTING -> {
                    item(key = "native-pause") {
                        ActionRowButton(
                            label = "暂停本机播放",
                            detail = snapshot.title.ifBlank { "暂停当前 Spotify 曲目" },
                            onClick = { sendNativeCommand(SpotifyNativeAudioService.ACTION_NATIVE_PAUSE) },
                            transformationSpec = transformationSpec
                        )
                    }
                }
                NativePlaybackPhase.PAUSED -> {
                    item(key = "native-resume") {
                        ActionRowButton(
                            label = "继续本机播放",
                            detail = "从 ${formatMillisClock(snapshot.positionMs)} 继续",
                            onClick = { sendNativeCommand(SpotifyNativeAudioService.ACTION_NATIVE_RESUME) },
                            transformationSpec = transformationSpec
                        )
                    }
                }
                else -> {
                    if (snapshot.hasTrack) {
                        item(key = "native-replay") {
                            ActionRowButton(
                                label = "重新在手表播放",
                                detail = "${snapshot.title} · 需直连蓝牙耳机",
                                onClick = { sendNativeCommand(SpotifyNativeAudioService.ACTION_NATIVE_REPLAY) },
                                transformationSpec = transformationSpec
                            )
                        }
                    }
                }
            }

            if (snapshot.hasNext) {
                item(key = "native-next") {
                    ActionRowButton(
                        label = "下一首",
                        detail = "队列 ${snapshot.queueIndex + 2} / ${snapshot.queueSize}",
                        onClick = { sendNativeCommand(SpotifyNativeAudioService.ACTION_NATIVE_NEXT) },
                        transformationSpec = transformationSpec
                    )
                }
            }

            if (snapshot.hasPrevious) {
                item(key = "native-prev") {
                    ActionRowButton(
                        label = "上一首",
                        detail = "队列 ${snapshot.queueIndex} / ${snapshot.queueSize}",
                        onClick = { sendNativeCommand(SpotifyNativeAudioService.ACTION_NATIVE_PREVIOUS) },
                        transformationSpec = transformationSpec
                    )
                }
            }

            if (snapshot.active) {
                item(key = "native-stop") {
                    ActionRowButton(
                        label = "停止本机播放",
                        detail = "结束播放并清除通知与唤醒锁",
                        onClick = { sendNativeCommand(SpotifyNativeAudioService.ACTION_NATIVE_STOP) },
                        transformationSpec = transformationSpec
                    )
                }
            }

            item(key = "native-pick-library") {
                ActionRowButton(
                    label = "去 Spotify 音乐库选歌",
                    detail = "在歌曲详情点击「在手表本机播放」",
                    onClick = onOpenSpotifyLibrary,
                    transformationSpec = transformationSpec
                )
            }

            item(key = "native-clear-auth") {
                ActionRowButton(
                    label = "清除本机播放凭证",
                    detail = "仅清除 librespot 凭证，不影响音乐库/遥控登录",
                    onClick = {
                        deviceSession = null
                        authorizedToken = null
                        pairingWithCore = false
                        authStatus = null
                        sendNativeCommand(SpotifyNativeAudioService.ACTION_NATIVE_CLEAR_AUTH)
                    },
                    transformationSpec = transformationSpec
                )
            }
        }
    }
}

private fun nativeStatusBody(snapshot: NativePlaybackSnapshot, connected: Boolean): String {
    if (!connected) return "正在连接手表本机 Spotify 播放服务…"
    val lines = mutableListOf<String>()
    if (snapshot.artist.isNotBlank()) {
        lines += snapshot.artist
    }
    if (snapshot.hasTrack) {
        val pos = formatMillisClock(snapshot.positionMs)
        val dur = if (snapshot.durationMs > 0L) formatMillisClock(snapshot.durationMs) else "--:--"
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
        lines += "本机凭证已就绪 · 去「Spotify 音乐库」选歌即可独立播放"
    }
    return lines.joinToString("\n")
}

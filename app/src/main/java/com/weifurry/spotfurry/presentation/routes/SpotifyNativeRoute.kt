package com.weifurry.spotfurry.presentation.routes

import android.content.ComponentName
import android.os.Bundle
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.LibraryMusic
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Stop
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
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
import com.weifurry.spotfurry.spotifynative.DevicePollOutcome
import com.weifurry.spotfurry.spotifynative.LibrespotBridge
import com.weifurry.spotfurry.spotifynative.NativePlaybackPhase
import com.weifurry.spotfurry.spotifynative.NativePlaybackSnapshot
import com.weifurry.spotfurry.spotifynative.NativeTrackItem
import com.weifurry.spotfurry.spotifynative.SpotifyDeviceAuthClient
import com.weifurry.spotfurry.spotifynative.SpotifyDeviceAuthSession
import com.weifurry.spotfurry.spotifynative.SpotifyNativeAudioService
import com.weifurry.spotfurry.spotifynative.SpotifyNativeAudioService.Companion.toNativeSnapshotOrNull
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

    // Connect librespot directly via Spotify AP (which validates account type via ProductInfo
    // without touching the globally rate-limited Keymaster /v1/me Web API endpoint).
    val pendingToken = authorizedToken
    LaunchedEffect(controller, pendingToken) {
        val activeController = controller ?: return@LaunchedEffect
        val token = pendingToken ?: return@LaunchedEffect
        if (snapshot.paired) {
            authorizedToken = null
            return@LaunchedEffect
        }

        pairingWithCore = true
        authStatus = "已拿到授权，正在直连 Spotify 校验并保存凭证…"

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
                    Text("手表独立播放")
                }
            }

            if (!LibrespotBridge.isAvailable) {
                item(key = "native-missing-so") {
                    InfoBanner(
                        title = "未加载本机播放内核",
                        body = LibrespotBridge.unavailableReason ?: "当前安装包缺少 libspotfurry_librespot.so",
                        tone = BannerTone.ERROR
                    )
                }
                return@TransformingLazyColumn
            }

            if (connectionError != null) {
                item(key = "native-conn-error") {
                    InfoBanner(
                        title = "服务未连接",
                        body = connectionError.orEmpty(),
                        tone = BannerTone.ERROR
                    )
                }
                item(key = "native-reconnect") {
                    MenuTile(
                        title = "重新连接服务",
                        subtitle = "重新绑定 Media3 本机服务",
                        icon = Icons.Filled.Refresh,
                        tone = TileTone.PRIMARY,
                        onClick = { reconnectTick += 1 },
                        transformationSpec = transformationSpec
                    )
                }
                return@TransformingLazyColumn
            }

            if (!snapshot.paired) {
                val pair = deviceSession
                if (pair != null && !pairingWithCore) {
                    val pendingTitle = pendingPlay?.items?.getOrNull(pendingPlay.startIndex)?.title
                    item(key = "native-pair-qr") {
                        QrPairingCard(
                            qrContent = pair.verificationUriComplete,
                            codeLabel = "配对码 ${pair.userCode}",
                            caption =
                                if (pendingTitle != null) {
                                    "扫码或打开 spotify.com/pair · 仅 Premium\n配对后播放：$pendingTitle"
                                } else {
                                    "手机扫码或打开 spotify.com/pair\n仅支持 Spotify Premium"
                                },
                            contentDescription = "Spotify 本机配对二维码"
                        )
                    }
                }

                val statusText = authStatus ?: snapshot.detail.takeIf { it.isNotBlank() }
                if (statusText != null) {
                    val statusTone =
                        when {
                            pairingWithCore -> BannerTone.WARNING
                            isNativeErrorStatus(statusText) -> BannerTone.ERROR
                            else -> BannerTone.NEUTRAL
                        }
                    item(key = "native-pair-status") {
                        InfoBanner(
                            title = if (pairingWithCore) "正在完成配对…" else "配对状态",
                            body = statusText,
                            tone = statusTone
                        )
                    }
                }

                item(key = "native-pair-refresh") {
                    MenuTile(
                        title = "刷新配对码",
                        subtitle = "重新生成二维码",
                        icon = Icons.Filled.Refresh,
                        tone = TileTone.SUBTLE,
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
                val statusTone =
                    when (snapshot.phase) {
                        NativePlaybackPhase.PLAYING -> BannerTone.SUCCESS
                        NativePlaybackPhase.FAILED,
                        NativePlaybackPhase.HEADPHONES -> BannerTone.ERROR
                        else -> BannerTone.NEUTRAL
                    }
                InfoBanner(
                    title = if (snapshot.hasTrack) snapshot.title else "已配对 · 待选歌",
                    body = nativeStatusBody(snapshot, controller != null),
                    tone = statusTone,
                    badge = snapshot.phase.label
                )
            }

            if (snapshot.hasTrack || snapshot.active) {
                val isActiveTransport =
                    snapshot.phase == NativePlaybackPhase.PLAYING ||
                        snapshot.phase == NativePlaybackPhase.LOADING ||
                        snapshot.phase == NativePlaybackPhase.CONNECTING
                item(key = "native-transport") {
                    TransportCluster(
                        isPlaying = isActiveTransport,
                        canPrevious = snapshot.hasPrevious,
                        canNext = snapshot.hasNext,
                        onPrevious = { sendNativeCommand(SpotifyNativeAudioService.ACTION_NATIVE_PREVIOUS) },
                        onPlayPause = {
                            when (snapshot.phase) {
                                NativePlaybackPhase.PLAYING,
                                NativePlaybackPhase.LOADING,
                                NativePlaybackPhase.CONNECTING ->
                                    sendNativeCommand(SpotifyNativeAudioService.ACTION_NATIVE_PAUSE)
                                NativePlaybackPhase.PAUSED ->
                                    sendNativeCommand(SpotifyNativeAudioService.ACTION_NATIVE_RESUME)
                                else ->
                                    if (snapshot.hasTrack) {
                                        sendNativeCommand(SpotifyNativeAudioService.ACTION_NATIVE_REPLAY)
                                    }
                            }
                        },
                        onNext = { sendNativeCommand(SpotifyNativeAudioService.ACTION_NATIVE_NEXT) }
                    )
                }
            }

            item(key = "native-pick-library") {
                MenuTile(
                    title = "去 Spotify 音乐库选歌",
                    subtitle = "挑选曲目在手表播放",
                    icon = Icons.Filled.LibraryMusic,
                    tone = TileTone.PRIMARY,
                    onClick = onOpenSpotifyLibrary,
                    transformationSpec = transformationSpec
                )
            }

            if (snapshot.active) {
                item(key = "native-stop") {
                    MenuTile(
                        title = "停止播放",
                        subtitle = "结束会话并清除通知",
                        icon = Icons.Filled.Stop,
                        tone = TileTone.DANGER,
                        onClick = { sendNativeCommand(SpotifyNativeAudioService.ACTION_NATIVE_STOP) },
                        transformationSpec = transformationSpec
                    )
                }
            }

            item(key = "native-clear-auth") {
                MenuTile(
                    title = "清除本机凭证",
                    subtitle = "仅退出 librespot，不影响遥控",
                    icon = Icons.Filled.DeleteOutline,
                    tone = TileTone.DANGER,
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

private fun isNativeErrorStatus(text: String): Boolean =
    text.contains("失败") ||
        text.contains("错误") ||
        text.contains("免费账号") ||
        text.contains("无法") ||
        text.contains("过期") ||
        text.contains("取消") ||
        text.contains("不支持") ||
        text.contains("未收到") ||
        text.contains("error", ignoreCase = true)

private fun nativeStatusBody(snapshot: NativePlaybackSnapshot, connected: Boolean): String {
    if (!connected) return "正在连接手表本机服务…"
    val lines = mutableListOf<String>()
    if (snapshot.hasTrack) {
        val pos = formatMillisClock(snapshot.positionMs)
        val dur = if (snapshot.durationMs > 0L) formatMillisClock(snapshot.durationMs) else "--:--"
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
        lines += "本机凭证已就绪，去音乐库点歌"
    }
    return lines.joinToString("\n")
}

package com.weifurry.spotfurry.presentation.routes

import android.content.ComponentName
import android.os.Bundle
import android.os.SystemClock
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.LibraryMusic
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.VerifiedUser
import androidx.compose.material.icons.filled.WifiTethering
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
import com.weifurry.spotfurry.spotifysoloist.AndroidZeroConfNsdRegistrar
import com.weifurry.spotfurry.spotifysoloist.SoloistBridgeClient
import com.weifurry.spotfurry.spotifysoloist.SoloistConnectRelayServer
import com.weifurry.spotfurry.spotifysoloist.SoloistCredentialStore
import com.weifurry.spotfurry.spotifysoloist.SoloistLanPairingEndpoint
import com.weifurry.spotfurry.spotifysoloist.SoloistLanPairingServer
import com.weifurry.spotfurry.spotifysoloist.SoloistPlaybackPhase
import com.weifurry.spotfurry.spotifysoloist.SoloistPlaybackSnapshot
import com.weifurry.spotfurry.spotifysoloist.SoloistTrackItem
import com.weifurry.spotfurry.spotifysoloist.SpotifySoloistAudioService
import com.weifurry.spotfurry.spotifysoloist.SpotifySoloistAudioService.Companion.toSoloistSnapshotOrNull
import com.weifurry.spotfurry.spotifysoloist.ZeroConfRelayEndpoint
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext

internal data class PendingSoloistPlay(
    val items: List<SoloistTrackItem>,
    val startIndex: Int
)

@Composable
internal fun SpotifySoloistRoute(
    pendingPlay: PendingSoloistPlay?,
    onPendingPlayConsumed: () -> Unit,
    onOpenSpotifyLibrary: () -> Unit,
    onBack: () -> Unit
) {
    val context = LocalContext.current
    val appContext = remember(context) { context.applicationContext }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val mainExecutor = remember(appContext) { ContextCompat.getMainExecutor(appContext) }
    val credentialStore = remember(appContext) { SoloistCredentialStore(appContext) }
    val bridgeClient = remember(credentialStore) { SoloistBridgeClient(credentialStore) }

    var snapshot by remember {
        mutableStateOf(
            SoloistPlaybackSnapshot(
                paired = credentialStore.hasConfig()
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
    var pairingEndpoint by remember { mutableStateOf<SoloistLanPairingEndpoint?>(null) }
    var pairingNotice by remember { mutableStateOf<String?>(null) }

    var serverLoggedIn by remember { mutableStateOf<Boolean?>(null) }
    var serverDeviceName by remember { mutableStateOf("") }
    var relayActive by remember { mutableStateOf(false) }
    var relayEndpoint by remember { mutableStateOf<ZeroConfRelayEndpoint?>(null) }
    var relayStatusText by remember { mutableStateOf<String?>(null) }
    var relaySuccessNotice by remember { mutableStateOf<String?>(null) }
    var probeStatusTick by remember { mutableIntStateOf(0) }

    fun sendSoloistCommand(
        action: String,
        args: Bundle = Bundle.EMPTY,
        onDone: (() -> Unit)? = null
    ) {
        val activeController = controller ?: return
        if (commandInFlight && action != SpotifySoloistAudioService.ACTION_SOLOIST_SYNC) return
        if (action != SpotifySoloistAudioService.ACTION_SOLOIST_SYNC) {
            commandInFlight = true
        }
        val future = activeController.sendCustomCommand(SessionCommand(action, Bundle.EMPTY), args)
        future.addListener(
            {
                if (action != SpotifySoloistAudioService.ACTION_SOLOIST_SYNC) {
                    commandInFlight = false
                }
                try {
                    val result = future.get()
                    if (result.resultCode == SessionResult.RESULT_SUCCESS) {
                        result.extras.toSoloistSnapshotOrNull()?.let { snapshot = it }
                    }
                } catch (_: Exception) {
                    activeController.sessionExtras.toSoloistSnapshotOrNull()?.let { snapshot = it }
                }
                onDone?.invoke()
            },
            mainExecutor
        )
    }

    // Bind MediaController only while STARTED so foreground Soloist playback survives screen-off.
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
                    ComponentName(appContext, SpotifySoloistAudioService::class.java)
                )
            val listener =
                object : MediaController.Listener {
                    override fun onExtrasChanged(controller: MediaController, extras: Bundle) {
                        extras.toSoloistSnapshotOrNull()?.let { snapshot = it }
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
                        connected.sessionExtras.toSoloistSnapshotOrNull()?.let { snapshot = it }
                        sendSoloistCommand(SpotifySoloistAudioService.ACTION_SOLOIST_SYNC)
                    } catch (_: Exception) {
                        controllerFuture = null
                        controller = null
                        connectionError = "无法连接手表云端 Soloist 播放服务"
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
            var server: SoloistLanPairingServer? = null
            try {
                val created =
                    SoloistLanPairingServer { baseUrlRaw, tokenRaw ->
                        runCatching {
                            val status = bridgeClient.verifyAndSaveConfig(baseUrlRaw, tokenRaw)
                            val deviceLabel = status.deviceName.ifBlank { "云端 Soloist" }
                            val qualityLabel =
                                formatBridgeQuality(status.audioQualityTier, status.sourceBitDepth)
                            val okMsg =
                                when {
                                    status.soloistExpired ->
                                        "已连接 $deviceLabel（Soloist 授权已过期，请在服务器续期）"
                                    !status.loggedIn ->
                                        "已连接 $deviceLabel（请在手表点击「手机同网配对云服务器」完成登录）"
                                    else ->
                                        "已连接 $deviceLabel，配置已加密存入手表 Keystore"
                                }
                            val resolvedDeviceName = status.zcDeviceName.ifBlank { status.deviceName }
                            mainExecutor.execute {
                                pairingNotice = null
                                serverLoggedIn = status.loggedIn
                                if (resolvedDeviceName.isNotBlank()) {
                                    serverDeviceName = resolvedDeviceName
                                }
                                snapshot =
                                    snapshot.copy(
                                        paired = true,
                                        deviceName = status.deviceName,
                                        audioQuality = qualityLabel,
                                        detail = okMsg
                                    )
                                sendSoloistCommand(SpotifySoloistAudioService.ACTION_SOLOIST_SYNC)
                            }
                            okMsg
                        }.onFailure { err ->
                            mainExecutor.execute {
                                pairingNotice = err.message ?: "服务器配置校验失败，请检查域名与 Bridge Token"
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

    val effectiveRelayDeviceName =
        serverDeviceName
            .ifBlank { snapshot.deviceName }
            .ifBlank { SoloistConnectRelayServer.DEFAULT_SERVICE_NAME }

    // Check remote Soloist login status once when paired and idle so unpaired cloud servers surface
    // the Watch-as-mDNS ZeroConf pairing controls immediately without fighting ACTION_SOLOIST_SYNC.
    LaunchedEffect(snapshot.paired, snapshot.serverUrl) {
        if (!snapshot.paired) {
            relayActive = false
            relayEndpoint = null
            relayStatusText = null
            relaySuccessNotice = null
            serverLoggedIn = null
            serverDeviceName = ""
            return@LaunchedEffect
        }
        if (snapshot.active) return@LaunchedEffect
        val status = withContext(Dispatchers.IO) { runCatching { bridgeClient.fetchStatus() }.getOrNull() }
        if (status != null) {
            serverLoggedIn = status.loggedIn
            val resolvedName = status.zcDeviceName.ifBlank { status.deviceName }
            if (resolvedName.isNotBlank()) {
                serverDeviceName = resolvedName
            }
        }
    }

    // Refresh login/device metadata after user taps "检测服务器状态".
    LaunchedEffect(probeStatusTick) {
        if (probeStatusTick <= 0 || !snapshot.paired) return@LaunchedEffect
        val status = withContext(Dispatchers.IO) { runCatching { bridgeClient.fetchStatus() }.getOrNull() }
        if (status != null) {
            serverLoggedIn = status.loggedIn
            val resolvedName = status.zcDeviceName.ifBlank { status.deviceName }
            if (resolvedName.isNotBlank()) {
                serverDeviceName = resolvedName
            }
        }
    }

    // Stop pairing relay if playback becomes active.
    LaunchedEffect(snapshot.active) {
        if (snapshot.active) {
            relayActive = false
            relaySuccessNotice = null
        }
    }

    // Host on-watch mDNS + HTTP ZeroConf pairing relay ONLY while explicitly enabled on this screen.
    DisposableEffect(relayActive, snapshot.paired, effectiveRelayDeviceName) {
        if (!relayActive || !snapshot.paired) {
            relayEndpoint = null
            onDispose { }
        } else {
            var disposed = false
            var relayServer: SoloistConnectRelayServer? = null
            try {
                val registrar = AndroidZeroConfNsdRegistrar(appContext)
                val created =
                    SoloistConnectRelayServer(
                        serviceName = effectiveRelayDeviceName,
                        forwarder = { method, rawQuery, contentType, body ->
                            bridgeClient.proxyZeroConf(
                                method = method,
                                rawQuery = rawQuery,
                                contentType = contentType,
                                body = body
                            )
                        },
                        nsdRegistrar = registrar,
                        onActivity = { activityMessage ->
                            mainExecutor.execute {
                                if (!disposed) {
                                    relayStatusText = activityMessage
                                }
                            }
                        }
                    )
                val endpoint = created.start()
                relayServer = created
                relayEndpoint = endpoint
                relayStatusText = "正在注册局域网 mDNS 广播…"
            } catch (e: Exception) {
                relayEndpoint = null
                relayStatusText = e.message ?: "无法启动本机同网配对广播服务"
                relayActive = false
            }

            onDispose {
                disposed = true
                relayEndpoint = null
                relayServer?.close()
            }
        }
    }

    // Poll remote login state every 2s while relaying and shut down the instant Soloist logs in.
    LaunchedEffect(relayActive) {
        if (!relayActive || !snapshot.paired) return@LaunchedEffect
        while (relayActive && snapshot.paired) {
            delay(SOLOIST_RELAY_POLL_MS)
            val status =
                withContext(Dispatchers.IO) { runCatching { bridgeClient.fetchStatus() }.getOrNull() }
                    ?: continue
            if (status.loggedIn) {
                val resolvedName = status.zcDeviceName.ifBlank { status.deviceName }
                if (resolvedName.isNotBlank()) {
                    serverDeviceName = resolvedName
                }
                serverLoggedIn = true
                relayActive = false
                relayStatusText = null
                relaySuccessNotice = "云端 Soloist 配对成功！现在可直接选歌播放"
                sendSoloistCommand(SpotifySoloistAudioService.ACTION_SOLOIST_SYNC) {
                    if (snapshot.phase == SoloistPlaybackPhase.ERROR) {
                        sendSoloistCommand(SpotifySoloistAudioService.ACTION_SOLOIST_PROBE)
                    }
                }
                break
            } else {
                serverLoggedIn = false
                if (status.soloistExpired) {
                    relayStatusText = "云端 Soloist 90 天构建已过期，请先在服务器更新"
                }
            }
        }
    }

    // Dispatch pending track/queue tapped from SpotifyLibraryRoute once connected and paired.
    LaunchedEffect(controller, snapshot.paired, pendingPlay) {
        val queued = pendingPlay ?: return@LaunchedEffect
        val activeController = controller ?: return@LaunchedEffect
        if (!snapshot.paired) return@LaunchedEffect
        val args = SpotifySoloistAudioService.encodeQueueArgs(queued.items, queued.startIndex)
        onPendingPlayConsumed()
        val future =
            activeController.sendCustomCommand(
                SessionCommand(SpotifySoloistAudioService.ACTION_SOLOIST_PLAY_QUEUE, Bundle.EMPTY),
                args
            )
        future.addListener(
            {
                try {
                    val result = future.get()
                    if (result.resultCode == SessionResult.RESULT_SUCCESS) {
                        result.extras.toSoloistSnapshotOrNull()?.let { snapshot = it }
                    }
                } catch (_: Exception) {
                    // Service pushes snapshots via sessionExtras.
                }
            },
            mainExecutor
        )
    }

    // Lightly sync snapshot while RESUMED and active so track metadata and position stay fresh.
    LaunchedEffect(controller, snapshot.active) {
        if (controller == null || !snapshot.active) return@LaunchedEffect
        while (snapshot.active) {
            lifecycle.currentStateFlow.first { it.isAtLeast(Lifecycle.State.RESUMED) }
            delay(SOLOIST_SYNC_POLL_MS)
            if (!lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) continue
            sendSoloistCommand(SpotifySoloistAudioService.ACTION_SOLOIST_SYNC)
        }
    }

    // Smoothly advance displayed playback clock between authoritative server snapshots while PLAYING.
    LaunchedEffect(snapshot.phase, snapshot.trackUri, snapshot.positionMs, snapshot.durationMs) {
        val basePositionMs = snapshot.positionMs.coerceAtLeast(0L)
        val durationMs = snapshot.durationMs.coerceAtLeast(0L)
        livePositionMs = basePositionMs
        liveDurationMs = durationMs
        if (snapshot.phase != SoloistPlaybackPhase.PLAYING) return@LaunchedEffect
        val anchoredAtMs = SystemClock.elapsedRealtime()
        while (snapshot.phase == SoloistPlaybackPhase.PLAYING) {
            lifecycle.currentStateFlow.first { it.isAtLeast(Lifecycle.State.RESUMED) }
            val elapsed = (SystemClock.elapsedRealtime() - anchoredAtMs).coerceAtLeast(0L)
            val estimated = basePositionMs + elapsed
            livePositionMs = if (durationMs > 0L) estimated.coerceAtMost(durationMs) else estimated
            delay(SOLOIST_CLOCK_TICK_MS)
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
            item(key = "soloist-header") {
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
                    Text("云端 Soloist")
                }
            }

            if (connectionError != null) {
                item(key = "soloist-conn-error") {
                    InfoBanner(
                        title = "服务未连接",
                        body = connectionError.orEmpty(),
                        tone = BannerTone.ERROR
                    )
                }
                item(key = "soloist-reconnect") {
                    MenuTile(
                        title = "重新连接服务",
                        subtitle = "重新绑定 Media3 Soloist 服务",
                        icon = Icons.Filled.Refresh,
                        tone = TileTone.PRIMARY,
                        onClick = { reconnectTick += 1 },
                        transformationSpec = transformationSpec
                    )
                }
                return@TransformingLazyColumn
            }

            if (!snapshot.paired) {
                val endpoint = pairingEndpoint
                if (endpoint != null) {
                    val pendingTitle = pendingPlay?.items?.getOrNull(pendingPlay.startIndex)?.title
                    item(key = "soloist-pair-qr") {
                        QrPairingCard(
                            qrContent = endpoint.url,
                            codeLabel = "${endpoint.host}:${endpoint.port}",
                            caption =
                                when {
                                    endpoint.isLoopbackOnly -> "请连 Wi-Fi 或 adb forward"
                                    pendingTitle != null -> "同 Wi-Fi 手机扫码配置云端服务器\n配对后播放：$pendingTitle"
                                    else -> "同 Wi-Fi 手机扫码配置云端服务器\n粘贴域名与 Bridge Token"
                                },
                            contentDescription = "局域网云端 Soloist 服务器配对二维码"
                        )
                    }
                }

                val statusText = pairingNotice ?: snapshot.detail.takeIf { it.isNotBlank() }
                if (statusText != null) {
                    item(key = "soloist-pair-status") {
                        InfoBanner(
                            title = "配置状态",
                            body = statusText,
                            tone = if (isSoloistErrorStatus(statusText)) BannerTone.ERROR else BannerTone.NEUTRAL
                        )
                    }
                }

                item(key = "soloist-pair-refresh") {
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

            item(key = "soloist-status") {
                val pos =
                    if (snapshot.phase == SoloistPlaybackPhase.PLAYING) {
                        livePositionMs
                    } else {
                        snapshot.positionMs
                    }
                val dur =
                    if (snapshot.phase == SoloistPlaybackPhase.PLAYING && liveDurationMs > 0L) {
                        liveDurationMs
                    } else {
                        snapshot.durationMs
                    }
                val statusTone =
                    when (snapshot.phase) {
                        SoloistPlaybackPhase.PLAYING -> BannerTone.SUCCESS
                        SoloistPlaybackPhase.ERROR -> BannerTone.ERROR
                        else -> BannerTone.NEUTRAL
                    }
                val badge = soloistBadge(snapshot)
                InfoBanner(
                    title = if (snapshot.hasTrack) snapshot.title.ifBlank { "云端 Soloist 播放" } else "已连云端 Soloist · 待选歌",
                    body = soloistStatusBody(snapshot, pos, dur, badge, controller != null),
                    tone = statusTone,
                    badge = badge
                )
            }

            if (relaySuccessNotice != null) {
                item(key = "soloist-relay-success") {
                    InfoBanner(
                        title = "云端配对成功",
                        body = relaySuccessNotice.orEmpty(),
                        tone = BannerTone.SUCCESS,
                        badge = "已登录"
                    )
                }
            }

            if (serverLoggedIn == false || relayActive || !relayStatusText.isNullOrBlank()) {
                val activeEndpoint = relayEndpoint
                val liveRelayText = relayStatusText?.takeIf { it.isNotBlank() }
                val relayBannerTone =
                    when {
                        liveRelayText != null && isSoloistErrorStatus(liveRelayText) -> BannerTone.ERROR
                        relayActive -> BannerTone.SUCCESS
                        else -> BannerTone.WARNING
                    }
                val relayBannerBody =
                    buildString {
                        append("手机连同一热点/Wi-Fi → 打开官方 Spotify App → 随便播一首歌后点设备列表选中「")
                        append(effectiveRelayDeviceName)
                        append("」")
                        if (relayActive && activeEndpoint != null) {
                            append('\n')
                            if (activeEndpoint.isLoopbackOnly) {
                                append("未检测到 Wi-Fi/热点局域网 IP（127.0.0.1:${activeEndpoint.port}），请连接同一热点或 Wi-Fi")
                            } else {
                                append("本机中继：${activeEndpoint.host}:${activeEndpoint.port}")
                            }
                        }
                        if (liveRelayText != null) {
                            append('\n')
                            append(liveRelayText)
                        }
                    }
                item(key = "soloist-zc-banner") {
                    InfoBanner(
                        title = if (relayActive) "正在广播配对服务" else "云端待配对 Spotify",
                        body = relayBannerBody,
                        tone = relayBannerTone,
                        badge = if (relayActive) "广播中" else "待配对"
                    )
                }
                item(key = "soloist-zc-toggle") {
                    MenuTile(
                        title = if (relayActive) "停止配对广播" else "手机同网配对云服务器",
                        subtitle =
                            if (relayActive) {
                                "关闭本机 mDNS 广播与配对中继"
                            } else {
                                "手表代广播设备，免电脑 / ZeroTier"
                            },
                        icon = if (relayActive) Icons.Filled.Stop else Icons.Filled.WifiTethering,
                        tone = if (relayActive) TileTone.DANGER else TileTone.PRIMARY,
                        onClick = {
                            if (relayActive) {
                                relayActive = false
                                relayStatusText = null
                            } else {
                                relaySuccessNotice = null
                                relayStatusText = null
                                relayActive = true
                            }
                        },
                        transformationSpec = transformationSpec
                    )
                }
            }

            if (snapshot.hasTrack || snapshot.active) {
                val isActiveTransport =
                    snapshot.phase == SoloistPlaybackPhase.PLAYING ||
                        snapshot.phase == SoloistPlaybackPhase.BUFFERING ||
                        snapshot.phase == SoloistPlaybackPhase.CONNECTING
                item(key = "soloist-transport") {
                    TransportCluster(
                        isPlaying = isActiveTransport,
                        canPrevious = snapshot.hasPrevious,
                        canNext = snapshot.hasNext,
                        onPrevious = { sendSoloistCommand(SpotifySoloistAudioService.ACTION_SOLOIST_PREVIOUS) },
                        onPlayPause = {
                            when (snapshot.phase) {
                                SoloistPlaybackPhase.PLAYING,
                                SoloistPlaybackPhase.BUFFERING,
                                SoloistPlaybackPhase.CONNECTING ->
                                    sendSoloistCommand(SpotifySoloistAudioService.ACTION_SOLOIST_PAUSE)
                                SoloistPlaybackPhase.PAUSED ->
                                    sendSoloistCommand(SpotifySoloistAudioService.ACTION_SOLOIST_RESUME)
                                else ->
                                    if (snapshot.hasTrack) {
                                        sendSoloistCommand(SpotifySoloistAudioService.ACTION_SOLOIST_REPLAY)
                                    }
                            }
                        },
                        onNext = { sendSoloistCommand(SpotifySoloistAudioService.ACTION_SOLOIST_NEXT) }
                    )
                }
            }

            item(key = "soloist-pick-library") {
                MenuTile(
                    title = "去 Spotify 音乐库选歌",
                    subtitle = "挑选曲目走云端 Soloist 播放",
                    icon = Icons.Filled.LibraryMusic,
                    tone = TileTone.PRIMARY,
                    onClick = onOpenSpotifyLibrary,
                    transformationSpec = transformationSpec
                )
            }

            item(key = "soloist-probe") {
                MenuTile(
                    title = if (commandInFlight) "正在检测服务器…" else "检测服务器状态",
                    subtitle = "验证 Soloist 登录与串流服务",
                    icon = Icons.Filled.VerifiedUser,
                    tone = TileTone.INFO,
                    onClick = {
                        relaySuccessNotice = null
                        sendSoloistCommand(SpotifySoloistAudioService.ACTION_SOLOIST_PROBE) {
                            probeStatusTick += 1
                        }
                    },
                    transformationSpec = transformationSpec
                )
            }

            if (snapshot.active) {
                item(key = "soloist-stop") {
                    MenuTile(
                        title = "停止播放",
                        subtitle = "结束云端串流并清除通知",
                        icon = Icons.Filled.Stop,
                        tone = TileTone.DANGER,
                        onClick = { sendSoloistCommand(SpotifySoloistAudioService.ACTION_SOLOIST_STOP) },
                        transformationSpec = transformationSpec
                    )
                }
            }

            if (!snapshot.active && !relayActive && serverLoggedIn != false) {
                item(key = "soloist-zc-repair") {
                    MenuTile(
                        title = "重新配对云端 Spotify 账号",
                        subtitle = "开启手表同网广播，用手机重新配对",
                        icon = Icons.Filled.WifiTethering,
                        tone = TileTone.SUBTLE,
                        onClick = {
                            relaySuccessNotice = null
                            relayStatusText = null
                            relayActive = true
                        },
                        transformationSpec = transformationSpec
                    )
                }
            }

            item(key = "soloist-clear-auth") {
                MenuTile(
                    title = "清除服务器配置",
                    subtitle = "移除云端域名与 Bridge Token",
                    icon = Icons.Filled.DeleteOutline,
                    tone = TileTone.DANGER,
                    onClick = {
                        pairingNotice = null
                        relayActive = false
                        relayEndpoint = null
                        relayStatusText = null
                        relaySuccessNotice = null
                        serverLoggedIn = null
                        serverDeviceName = ""
                        sendSoloistCommand(SpotifySoloistAudioService.ACTION_SOLOIST_CLEAR_AUTH)
                    },
                    transformationSpec = transformationSpec
                )
            }
        }
    }
}

private fun formatBridgeQuality(tier: String, bitDepth: Int?): String {
    val cleanTier = tier.trim()
    return when {
        cleanTier.isNotBlank() && bitDepth != null && bitDepth > 0 -> "$cleanTier ${bitDepth}bit"
        cleanTier.isNotBlank() -> cleanTier
        bitDepth != null && bitDepth > 0 -> "${bitDepth}bit"
        else -> ""
    }
}

private fun soloistBadge(snapshot: SoloistPlaybackSnapshot): String =
    when {
        snapshot.phase == SoloistPlaybackPhase.ERROR -> snapshot.phase.label
        snapshot.audioQuality.isNotBlank() && snapshot.phase == SoloistPlaybackPhase.PLAYING ->
            snapshot.audioQuality
        snapshot.hasTrack || snapshot.phase != SoloistPlaybackPhase.IDLE ->
            snapshot.phase.label
        snapshot.audioQuality.isNotBlank() -> snapshot.audioQuality
        snapshot.deviceName.isNotBlank() -> snapshot.deviceName
        else -> snapshot.phase.label
    }

private fun isSoloistErrorStatus(text: String): Boolean =
    text.contains("失败") ||
        text.contains("错误") ||
        text.contains("无法") ||
        text.contains("失效") ||
        text.contains("过期") ||
        text.contains("无效") ||
        text.contains("未授权") ||
        text.contains("拒绝") ||
        text.contains("error", ignoreCase = true)

private fun soloistStatusBody(
    snapshot: SoloistPlaybackSnapshot,
    positionMs: Long,
    durationMs: Long,
    badge: String,
    connected: Boolean
): String {
    if (!connected) return "正在连接手表云端 Soloist 服务…"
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
    val metaParts =
        buildList {
            if (snapshot.deviceName.isNotBlank() && snapshot.deviceName != badge) {
                add(snapshot.deviceName)
            }
            if (snapshot.audioQuality.isNotBlank() && snapshot.audioQuality != badge) {
                add(snapshot.audioQuality)
            }
        }
    if (metaParts.isNotEmpty()) {
        lines += metaParts.joinToString(" · ")
    }
    if (snapshot.detail.isNotBlank()) {
        lines += snapshot.detail
    } else if (!snapshot.hasTrack) {
        lines += "云端服务器已连接，去音乐库选歌或检测状态"
    }
    return lines.joinToString("\n")
}

private const val SOLOIST_SYNC_POLL_MS = 1_500L
private const val SOLOIST_CLOCK_TICK_MS = 500L
private const val SOLOIST_RELAY_POLL_MS = 2_000L

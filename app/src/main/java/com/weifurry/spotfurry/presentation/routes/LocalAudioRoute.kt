package com.weifurry.spotfurry.presentation.routes

import android.content.ComponentName
import android.os.Bundle
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.SwapHoriz
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.media3.common.C
import androidx.media3.common.Player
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
import com.weifurry.spotfurry.audio.LocalAudioService
import com.weifurry.spotfurry.audio.LocalAudioService.Companion.toTrialSnapshotOrNull
import com.weifurry.spotfurry.audio.TrialCommand
import com.weifurry.spotfurry.audio.TrialPhase
import com.weifurry.spotfurry.audio.TrialSnapshot
import com.weifurry.spotfurry.audio.formatTrialProgress
import com.weifurry.spotfurry.presentation.components.BannerTone
import com.weifurry.spotfurry.presentation.components.InfoBanner
import com.weifurry.spotfurry.presentation.components.MenuTile
import com.weifurry.spotfurry.presentation.components.TileTone
import kotlinx.coroutines.delay

@Composable
internal fun LocalAudioRoute(
    onBack: () -> Unit
) {
    val context = LocalContext.current
    val appContext = remember(context) { context.applicationContext }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val mainExecutor = remember(appContext) { ContextCompat.getMainExecutor(appContext) }

    val report by LocalAudioService.trialReport.collectAsStateWithLifecycle()
    var snapshot by remember { mutableStateOf(TrialSnapshot()) }
    var controller by remember { mutableStateOf<MediaController?>(null) }
    var connectionError by remember { mutableStateOf<String?>(null) }
    var commandInFlight by remember { mutableStateOf(false) }
    var reconnectTick by remember { mutableIntStateOf(0) }

    fun applyAuthoritativeSnapshot(
        extrasSnapshot: TrialSnapshot,
        activeController: MediaController
    ) {
        if (controller !== activeController) return
        snapshot =
            if (extrasSnapshot.phase == TrialPhase.PLAYING && activeController.isPlaying) {
                val duration = activeController.duration
                val safeDuration =
                    if (duration == C.TIME_UNSET || duration < 0L) extrasSnapshot.durationMs else duration
                TrialSnapshot.sample(
                    phase = TrialPhase.PLAYING,
                    index = extrasSnapshot.index,
                    position = activeController.currentPosition,
                    duration = safeDuration
                )
            } else {
                extrasSnapshot
            }
    }

    fun syncFromController(activeController: MediaController) {
        activeController.sessionExtras.toTrialSnapshotOrNull()?.let { extrasSnapshot ->
            applyAuthoritativeSnapshot(extrasSnapshot, activeController)
        }
    }

    fun sendTrialCommand(command: TrialCommand) {
        val activeController = controller ?: return
        if (commandInFlight || !snapshot.allows(command)) return
        commandInFlight = true
        val future =
            activeController.sendCustomCommand(
                SessionCommand(LocalAudioService.commandAction(command), Bundle.EMPTY),
                Bundle.EMPTY
            )
        future.addListener(
            {
                if (controller !== activeController) return@addListener
                commandInFlight = false
                try {
                    val result = future.get()
                    if (result.resultCode == SessionResult.RESULT_SUCCESS) {
                        result.extras.toTrialSnapshotOrNull()?.let {
                            applyAuthoritativeSnapshot(it, activeController)
                        }
                    }
                } catch (_: Exception) {
                    syncFromController(activeController)
                }
            },
            mainExecutor
        )
    }

    // Bind MediaController only while STARTED so returning to the watch face releases UI resources
    // without stopping or restarting foreground playback in LocalAudioService.
    DisposableEffect(lifecycle, appContext, reconnectTick) {
        var controllerFuture: ListenableFuture<MediaController>? = null
        var boundController: MediaController? = null
        var playerListener: Player.Listener? = null

        fun detachController() {
            val existing = boundController
            val listener = playerListener
            if (existing != null && listener != null) {
                existing.removeListener(listener)
            }
            boundController = null
            playerListener = null
            controller = null
            commandInFlight = false
            controllerFuture?.let { MediaController.releaseFuture(it) }
            controllerFuture = null
        }

        fun attachController() {
            if (controllerFuture != null) return
            connectionError = null
            val token = SessionToken(appContext, ComponentName(appContext, LocalAudioService::class.java))
            val sessionListener =
                object : MediaController.Listener {
                    override fun onExtrasChanged(controller: MediaController, extras: Bundle) {
                        extras.toTrialSnapshotOrNull()?.let {
                            applyAuthoritativeSnapshot(it, controller)
                        }
                    }

                    override fun onDisconnected(controller: MediaController) {
                        if (boundController === controller) {
                            detachController()
                            connectionError = "试听服务已断开"
                        }
                    }
                }
            val future =
                MediaController.Builder(appContext, token)
                    .setListener(sessionListener)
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
                        val listener =
                            object : Player.Listener {
                                override fun onPlaybackStateChanged(playbackState: Int) {
                                    syncFromController(connected)
                                }

                                override fun onIsPlayingChanged(isPlaying: Boolean) {
                                    syncFromController(connected)
                                }
                            }
                        connected.addListener(listener)
                        boundController = connected
                        playerListener = listener
                        controller = connected
                        syncFromController(connected)

                        val syncFuture =
                            connected.sendCustomCommand(
                                SessionCommand(LocalAudioService.ACTION_TRIAL_SYNC, Bundle.EMPTY),
                                Bundle.EMPTY
                            )
                        syncFuture.addListener(
                            sync@{
                                if (boundController !== connected) return@sync
                                try {
                                    val result = syncFuture.get()
                                    if (result.resultCode == SessionResult.RESULT_SUCCESS) {
                                        result.extras.toTrialSnapshotOrNull()?.let { applyAuthoritativeSnapshot(it, connected) }
                                    }
                                } catch (_: Exception) {
                                    // Keep existing extras snapshot if sync fails transiently.
                                }
                            },
                            mainExecutor
                        )
                    } catch (_: Exception) {
                        controllerFuture = null
                        controller = null
                        connectionError = "无法连接本机试听服务"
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

    // Poll actual player position only while playing and visible; never extrapolate from wall time.
    LaunchedEffect(controller, snapshot.phase) {
        val activeController = controller ?: return@LaunchedEffect
        if (snapshot.phase != TrialPhase.PLAYING) return@LaunchedEffect
        while (true) {
            delay(POSITION_POLL_INTERVAL_MS)
            if (controller !== activeController || snapshot.phase != TrialPhase.PLAYING) break
            val authoritative = activeController.sessionExtras.toTrialSnapshotOrNull()
            if (authoritative != null && authoritative.phase != TrialPhase.PLAYING) {
                snapshot = authoritative
                break
            }
            if (!activeController.isPlaying) {
                // Buffering can interrupt isPlaying without a change of trial phase.
                continue
            }
            val duration = activeController.duration
            val safeDuration =
                if (duration == C.TIME_UNSET || duration < 0L) snapshot.durationMs else duration
            snapshot =
                TrialSnapshot.sample(
                    phase = TrialPhase.PLAYING,
                    index = authoritative?.index ?: snapshot.index,
                    position = activeController.currentPosition,
                    duration = safeDuration
                )
        }
    }

    val listState = rememberTransformingLazyColumnState()
    val transformationSpec = rememberTransformationSpec()
    val primaryCommand = snapshot.primary
    val otherTitle = TrialSnapshot.trackTitles[snapshot.otherIndex]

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
            item(key = "local-audio-header") {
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
                    Text("手表本地试听")
                }
            }

            item(key = "local-audio-status") {
                InfoBanner(
                    title = snapshot.title,
                    body = statusBody(snapshot, controller != null, connectionError),
                    tone = statusBannerTone(snapshot, connectionError),
                    badge = if (connectionError != null) "连接异常" else snapshot.phase.label
                )
            }

            if (connectionError != null) {
                item(key = "local-audio-reconnect") {
                    MenuTile(
                        title = "重新连接服务",
                        subtitle = "重新绑定 Media3 本地试听服务",
                        icon = Icons.Filled.Refresh,
                        tone = TileTone.PRIMARY,
                        onClick = { reconnectTick += 1 },
                        transformationSpec = transformationSpec
                    )
                }
            } else {
                item(key = "local-audio-primary") {
                    MenuTile(
                        title = primaryLabel(primaryCommand, snapshot),
                        subtitle = primaryDetail(primaryCommand, snapshot, controller != null),
                        icon = primaryIcon(primaryCommand),
                        tone = TileTone.PRIMARY,
                        onClick = { sendTrialCommand(primaryCommand) },
                        transformationSpec = transformationSpec
                    )
                }

                if (snapshot.allows(TrialCommand.OTHER)) {
                    item(key = "local-audio-other") {
                        MenuTile(
                            title = "切换「$otherTitle」",
                            subtitle = "切到另一段 24 秒内置离线样音",
                            icon = Icons.Filled.SwapHoriz,
                            tone = TileTone.DEFAULT,
                            onClick = { sendTrialCommand(TrialCommand.OTHER) },
                            transformationSpec = transformationSpec
                        )
                    }
                }

                if (snapshot.allows(TrialCommand.STOP) && primaryCommand != TrialCommand.STOP) {
                    item(key = "local-audio-stop") {
                        MenuTile(
                            title = "停止试听",
                            subtitle = "结束播放并清除通知与唤醒锁",
                            icon = Icons.Filled.Stop,
                            tone = TileTone.DANGER,
                            onClick = { sendTrialCommand(TrialCommand.STOP) },
                            transformationSpec = transformationSpec
                        )
                    }
                }
            }

            report?.let { result ->
                item(key = "local-audio-report") {
                    InfoBanner(
                        title = if (result.phase == TrialPhase.HEADPHONES) "输出中断或不可用" else "最近一次试听",
                        body = result.summary,
                        badge = if (result.phase == TrialPhase.HEADPHONES) null else result.phase.label
                    )
                }
            }

            item(key = "local-audio-note") {
                InfoBanner(
                    title = "本地离线样音说明",
                    body = "内置样音，离线可用。熄屏几秒后亮屏查看进度变化。输出取自系统音频路由，是否出声请以实际听感为准。",
                    tone = BannerTone.NEUTRAL
                )
            }
        }
    }
}

private fun statusBannerTone(
    snapshot: TrialSnapshot,
    connectionError: String?
): BannerTone =
    when {
        connectionError != null || snapshot.phase == TrialPhase.FAILED -> BannerTone.ERROR
        snapshot.phase == TrialPhase.PLAYING -> BannerTone.SUCCESS
        snapshot.phase == TrialPhase.HEADPHONES || snapshot.phase == TrialPhase.TIMEOUT -> BannerTone.WARNING
        else -> BannerTone.NEUTRAL
    }

private fun primaryIcon(command: TrialCommand): ImageVector =
    when (command) {
        TrialCommand.START, TrialCommand.RESUME -> Icons.Filled.PlayArrow
        TrialCommand.PAUSE -> Icons.Filled.Pause
        TrialCommand.STOP -> Icons.Filled.Stop
        TrialCommand.OTHER -> Icons.Filled.SwapHoriz
    }

private fun statusBody(
    snapshot: TrialSnapshot,
    connected: Boolean,
    connectionError: String?
): String {
    if (connectionError != null) {
        return "$connectionError\n本地离线样音 · 非 Spotify"
    }
    val progressLine = "进度 ${formatTrialProgress(snapshot)}"
    val hint =
        when {
            !connected -> "正在连接本机播放器…"
            snapshot.phase == TrialPhase.IDLE -> "离线样音 · 点击下方开始（进入不自动播放）"
            snapshot.phase == TrialPhase.PREPARING -> "正在加载内置样音，可随时停止"
            snapshot.phase == TrialPhase.PLAYING -> "本机后台播放中 · 返回表盘可继续"
            snapshot.phase == TrialPhase.PAUSED -> "已暂停 · 进度保持不变"
            snapshot.phase == TrialPhase.ENDED -> "本段样音已完整播完，已释放资源"
            snapshot.phase == TrialPhase.STOPPED -> "已停止并释放通知与唤醒锁"
            snapshot.phase == TrialPhase.HEADPHONES -> "耳机已断开或已开启仅蓝牙耳机模式（可在「实验与工具」关闭）"
            snapshot.phase == TrialPhase.TIMEOUT -> "准备或暂停超时，已自动停止"
            else -> "样音播放异常，已释放播放器"
        }
    return "$progressLine\n$hint"
}

private fun primaryLabel(command: TrialCommand, snapshot: TrialSnapshot): String =
    when (command) {
        TrialCommand.START ->
            if (snapshot.phase == TrialPhase.IDLE) "开始试听「${snapshot.title}」"
            else "重新试听「${snapshot.title}」"
        TrialCommand.PAUSE -> "暂停试听"
        TrialCommand.RESUME -> "继续试听"
        TrialCommand.STOP -> "停止准备"
        TrialCommand.OTHER -> "切换样音"
    }

private fun primaryDetail(
    command: TrialCommand,
    snapshot: TrialSnapshot,
    connected: Boolean
): String {
    if (!connected) return "等待服务连接完成后可用"
    return when (command) {
        TrialCommand.START -> "通过手表扬声器或蓝牙耳机播放 24 秒离线样音"
        TrialCommand.PAUSE -> "暂停当前样音「${snapshot.title}」"
        TrialCommand.RESUME -> "从 ${formatTrialProgress(snapshot)} 继续"
        TrialCommand.STOP -> "取消当前加载并释放试听会话"
        TrialCommand.OTHER -> "切换另一段样音"
    }
}

private const val POSITION_POLL_INTERVAL_MS = 500L

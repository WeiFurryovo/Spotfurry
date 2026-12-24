package com.weifurry.spotfurry.presentation.routes

import android.content.ComponentName
import android.os.Bundle
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.GraphicEq
import androidx.compose.material.icons.filled.LibraryMusic
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.SkipNext
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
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
import com.weifurry.spotfurry.presentation.components.LocalVolumePanel
import com.weifurry.spotfurry.presentation.components.PlayerAction
import com.weifurry.spotfurry.presentation.components.PlayerMenu
import com.weifurry.spotfurry.presentation.components.PlayerSurface
import com.weifurry.spotfurry.presentation.components.playbackFraction
import kotlinx.coroutines.delay

@Composable
internal fun LocalAudioRoute(
    onBack: () -> Unit,
    interactive: Boolean,
    fromHome: Boolean = false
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
    LaunchedEffect(controller, snapshot.phase, interactive) {
        if (!interactive) return@LaunchedEffect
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

    var showMore by remember { mutableStateOf(false) }
    var showVolume by remember { mutableStateOf(false) }
    var showReport by remember { mutableStateOf(false) }
    val ready = controller != null && !commandInFlight && connectionError == null
    val primary = snapshot.primary
    val other = TrialSnapshot.trackTitles[snapshot.otherIndex]
    val progress = formatTrialProgress(snapshot)
    val detail = when {
        connectionError != null -> "连接失败 · 点按重连"
        controller == null -> "连接中"
        snapshot.phase == TrialPhase.PLAYING -> progress
        snapshot.phase == TrialPhase.IDLE -> "未开始"
        snapshot.phase == TrialPhase.HEADPHONES -> "检查耳机"
        else -> snapshot.phase.label
    }
    val history = PlayerAction(Icons.Filled.History, "试听记录") { showReport = true }
    PlayerSurface(
        title = snapshot.title,
        subtitle = "本地 · $detail",
        header = if (fromHome) PlayerAction(Icons.Filled.LibraryMusic, "音乐库", click = onBack)
            else PlayerAction(Icons.Filled.GraphicEq, "查看试听详情") { showReport = true },
        previous = PlayerAction(Icons.Filled.Stop, "停止试听", ready && snapshot.active && primary != TrialCommand.STOP) {
            sendTrialCommand(TrialCommand.STOP)
        },
        primary = if (connectionError != null) {
            PlayerAction(Icons.Filled.Refresh, "重新连接服务") { reconnectTick++ }
        } else {
            PlayerAction(primaryIcon(primary), primaryLabel(primary, snapshot), ready) { sendTrialCommand(primary) }
        },
        next = PlayerAction(Icons.Filled.SkipNext, "切换到$other", ready && snapshot.allows(TrialCommand.OTHER)) {
            sendTrialCommand(TrialCommand.OTHER)
        },
        shortcut = history,
        progress = playbackFraction(snapshot.positionMs, snapshot.durationMs),
        timeLabel = if (detail == progress) progress else "$detail · $progress",
        onVolume = { showVolume = true },
        onMore = { showMore = true }
    )
    LocalVolumePanel(showVolume, interactive) { showVolume = false }
    PlayerMenu(showMore || showReport, if (showReport) "试听记录" else "本地试听", {
        showMore = false
        showReport = false
    }) { spec ->
        if (!showReport) {
            item(key = "return") {
                MenuTile(title = if (fromHome) "音乐库" else "返回开发者选项", icon = Icons.AutoMirrored.Filled.ArrowBack,
                    onClick = {
                        showMore = false
                        onBack()
                    }, transformationSpec = spec)
            }
        }
        item(key = "status") {
            InfoBanner(title = snapshot.title, body = statusBody(snapshot, controller != null, connectionError),
                tone = statusBannerTone(snapshot, connectionError))
        }
        item(key = "report") {
            val last = report
            InfoBanner(title = "最近一次试听", body = last?.summary ?: "播放后可查看音频输出、切换次数和熄屏期间的进度。",
                badge = last?.phase?.let { if (it == TrialPhase.HEADPHONES) "输出中断" else it.label })
        }
        item(key = "note") {
            InfoBanner(title = "离线样音", body = "两段内置样音各 24 秒。进度按非交互期间累计，输出取自最近一次有效音频路由。")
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
        TrialCommand.OTHER -> Icons.Filled.SkipNext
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
            snapshot.phase == TrialPhase.HEADPHONES -> "耳机已断开或已开启仅蓝牙耳机模式（可在「开发者选项」关闭）"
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

private const val POSITION_POLL_INTERVAL_MS = 500L

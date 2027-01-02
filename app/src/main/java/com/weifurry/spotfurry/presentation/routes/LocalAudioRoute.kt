@file:OptIn(com.google.android.horologist.annotations.ExperimentalHorologistApi::class)

package com.weifurry.spotfurry.presentation.routes

import android.content.ComponentName
import android.os.Bundle
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.QueueMusic
import androidx.compose.material.icons.filled.AddCircleOutline
import androidx.compose.material.icons.filled.FolderOpen
import com.weifurry.spotfurry.audio.LocalDocument
import com.weifurry.spotfurry.widevine.WidevineInput
import com.weifurry.spotfurry.stream.OnlineInput
import com.weifurry.spotfurry.stream.StreamStage
import com.weifurry.spotfurry.playback.WatchQueueView
import com.weifurry.spotfurry.playback.WatchSource
import com.weifurry.spotfurry.playback.watchPlayback
import com.weifurry.spotfurry.presentation.components.rememberLocalRotaryVolume
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.MoreHoriz
import androidx.compose.material.icons.filled.GraphicEq
import androidx.compose.material.icons.filled.LibraryMusic
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.SkipNext
import androidx.compose.material.icons.filled.SkipPrevious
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
import androidx.compose.ui.text.style.TextAlign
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
import androidx.wear.compose.material.ChipDefaults
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.material3.Text
import com.google.android.horologist.compose.material.Chip
import com.google.android.horologist.images.base.paintable.ImageVectorPaintable.Companion.asPaintable
import com.google.common.util.concurrent.ListenableFuture
import com.weifurry.spotfurry.audio.LocalAudioService
import com.weifurry.spotfurry.audio.LocalAudioService.Companion.toTrialSnapshotOrNull
import com.weifurry.spotfurry.audio.TrialCommand
import com.weifurry.spotfurry.audio.TrialPhase
import com.weifurry.spotfurry.audio.TrialSnapshot
import com.weifurry.spotfurry.audio.formatTrialProgress
import com.weifurry.spotfurry.presentation.components.BannerTone
import com.weifurry.spotfurry.presentation.components.InfoBanner
import com.weifurry.spotfurry.presentation.components.LocalVolumePanel
import com.weifurry.spotfurry.presentation.components.PlayerAction
import com.weifurry.spotfurry.presentation.components.PlayerMenu
import com.weifurry.spotfurry.presentation.components.PlayerSurface
import com.weifurry.spotfurry.presentation.components.playbackFraction
import com.weifurry.spotfurry.presentation.components.rememberSpotifyArtwork
import com.weifurry.spotfurry.presentation.theme.SpotfurryColors
import kotlinx.coroutines.delay

@Composable
internal fun LocalAudioRoute(
    onBack: () -> Unit,
    interactive: Boolean,
    fromHome: Boolean = false,
    onBrowse: (() -> Unit)? = null,
    onOpenQueue: (() -> Unit)? = null,
    trackUrl: String? = null,
    coverUrl: String? = null,
    document: LocalDocument? = null,
    widevine: WidevineInput? = null,
    online: OnlineInput? = null,
    onReselect: (() -> Unit)? = null,
    watchQueue: WatchQueueView? = null,
    onPreviousLocal: () -> Unit = {},
    onNextLocal: () -> Unit = {},
    saves: SaveActions? = null
) {
    val context = LocalContext.current
    val appContext = remember(context) { context.applicationContext }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val mainExecutor = remember(appContext) { ContextCompat.getMainExecutor(appContext) }

    val report by LocalAudioService.trialReport.collectAsStateWithLifecycle()
    val live by watchPlayback.active.collectAsStateWithLifecycle()
    val activeDocument = live?.takeIf { it.source != WatchSource.SAMPLE }
    val drmMode = activeDocument?.source == WatchSource.WIDEVINE || widevine != null
    val drmStep by LocalAudioService.widevineStep.collectAsStateWithLifecycle()
    val stream by LocalAudioService.streamReport.collectAsStateWithLifecycle()
    val streamMode = online != null || activeDocument?.source == WatchSource.ONLINE
    val fileMode = activeDocument != null || document != null || drmMode || streamMode
    var streamRequested by remember(online) { mutableStateOf(false) }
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
        // A newly confirmed source must not inherit the previous source's terminal extras.
        if (online != null && !streamRequested && !extrasSnapshot.active) return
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
        if (!interactive || commandInFlight || !snapshot.allows(command) ||
            !lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
        ) return
        if (command == TrialCommand.START && (fromHome || watchPlayback.active.value != null)) return
        if (command == TrialCommand.OTHER && fileMode) return
        val open = (widevine?.file ?: document)?.takeIf { command == TrialCommand.START }
        val network = online?.takeIf { command == TrialCommand.START }
        val action = when {
            network != null -> LocalAudioService.ACTION_ONLINE_START
            open == null -> LocalAudioService.commandAction(command)
            widevine != null -> LocalAudioService.ACTION_WIDEVINE_START
            else -> LocalAudioService.ACTION_DOCUMENT_START
        }
        val args = if (network != null) Bundle().apply {
            putString(LocalAudioService.EXTRA_MANIFEST, network.manifest.toString())
            network.license?.let { putString(LocalAudioService.EXTRA_LICENSE_SERVER, it.toString()) }
        } else if (fromHome && activeDocument?.source == WatchSource.PLAYPLAY) Bundle().apply {
            // A command from an old controller must not pause or stop the next song.
            putLong(LocalAudioService.EXTRA_WATCH_OWNER, activeDocument.id)
        } else if (open == null) Bundle.EMPTY else Bundle().apply {
            putString(LocalAudioService.EXTRA_DOCUMENT, open.location)
            putString(LocalAudioService.EXTRA_TITLE, open.title)
            if (widevine != null) putString(LocalAudioService.EXTRA_LICENSE_SERVER, widevine.server.toString())
        }
        if (network != null) streamRequested = true
        commandInFlight = true
        val future =
            activeController.sendCustomCommand(
                SessionCommand(action, Bundle.EMPTY),
                args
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
                    } else {
                        syncFromController(activeController)
                        if (command == TrialCommand.START) {
                            streamRequested = false
                            connectionError = "启动被拒绝，请重新选择"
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
                            connectionError = "播放服务已断开"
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
                        connectionError = "无法连接本机播放服务"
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
    val title = activeDocument?.track?.title ?: online?.title ?: widevine?.file?.title ?: document?.title ?: snapshot.title
    val ready = interactive && controller != null && !commandInFlight && connectionError == null &&
        (snapshot.active || (!fromHome && live == null))
    val primary = if ((drmMode || streamMode) && snapshot.phase == TrialPhase.PREPARING) TrialCommand.PAUSE else snapshot.primary
    val other = TrialSnapshot.trackTitles[snapshot.otherIndex]
    val progress = formatTrialProgress(snapshot)
    val detail = when {
        connectionError != null -> "连接失败 · 点按重连"
        controller == null -> "连接中"
        streamMode && snapshot.phase == TrialPhase.PREPARING -> stream?.stage?.label ?: "加载清单"
        streamMode && snapshot.phase == TrialPhase.PLAYING && stream?.stage == StreamStage.VERIFYING -> "确认输出"
        streamMode && snapshot.phase == TrialPhase.FAILED -> "失败 · 查看详情"
        streamMode && snapshot.phase == TrialPhase.PLAYING && online?.sample == com.weifurry.spotfurry.stream.StreamSample.WIDEVINE -> "直播中"
        snapshot.phase == TrialPhase.PLAYING -> progress
        snapshot.phase == TrialPhase.IDLE -> "未开始"
        drmMode && snapshot.phase == TrialPhase.PREPARING -> drmStep?.label ?: "准备中"
        snapshot.phase == TrialPhase.FAILED -> "播放失败"
        snapshot.phase == TrialPhase.TIMEOUT -> "播放超时"
        snapshot.phase == TrialPhase.HEADPHONES -> "检查耳机"
        else -> snapshot.phase.label
    }
    val history = PlayerAction(Icons.Filled.History, "播放记录") { showReport = true }
    val menu = PlayerAction(Icons.Filled.MoreHoriz, "歌曲操作") { showMore = true }
    val queue = onOpenQueue?.let { PlayerAction(Icons.AutoMirrored.Filled.QueueMusic, "播放队列", click = it) }
    val localQueue = watchQueue?.takeIf {
        fromHome && activeDocument?.source == WatchSource.PLAYPLAY && activeDocument.id == it.session
    }
    val canSwitch = interactive && !commandInFlight && localQueue?.busy == false
    val queueNotice = localQueue?.queueNotice
    val rotaryActive = interactive && !showVolume && !showMore && !showReport
    val localRotary = rememberLocalRotaryVolume(rotaryActive)
    PlayerSurface(
        title = title,
        subtitle = when {
            queueNotice != null -> queueNotice
            streamMode -> "${online?.format?.name ?: stream?.format?.name ?: "在线"} · $detail"
            drmMode -> "Widevine · $detail"
            activeDocument?.source == WatchSource.PLAYPLAY && snapshot.phase in listOf(TrialPhase.PLAYING, TrialPhase.PAUSED) ->
                activeDocument.track.artist.ifBlank { "本机 · $detail" }
            fileMode -> "文件 · $detail"
            else -> "试听 · $detail"
        },
        header = menu,
        watchOutput = true,
        trackControls = localQueue != null,
        previous = if (localQueue != null) {
            PlayerAction(Icons.Filled.SkipPrevious, "上一首", canSwitch && localQueue.canPrevious, click = onPreviousLocal)
        } else PlayerAction(Icons.Filled.Stop, "停止播放", ready && snapshot.active && primary != TrialCommand.STOP) {
            sendTrialCommand(TrialCommand.STOP)
        },
        primary = if (connectionError != null) {
            PlayerAction(Icons.Filled.Refresh, "重新连接服务") { reconnectTick++ }
        } else if (localQueue != null && primary == TrialCommand.STOP) {
            PlayerAction(Icons.Filled.Stop, "取消加载", interactive) { watchPlayback.stop(localQueue.session) }
        } else {
            PlayerAction(primaryIcon(primary), primaryLabel(primary, title), ready) { sendTrialCommand(primary) }
        },
        next = when {
            localQueue != null -> PlayerAction(Icons.Filled.SkipNext, "下一首", canSwitch && localQueue.canNext, click = onNextLocal)
            streamMode && !fromHome && snapshot.active -> PlayerAction(Icons.Filled.GraphicEq, "在线播放状态") { showMore = true }
            streamMode && !fromHome -> PlayerAction(Icons.Filled.LibraryMusic, "重新选择来源", onReselect != null && !commandInFlight) { onReselect?.invoke() }
            drmMode && !fromHome && snapshot.active -> PlayerAction(Icons.Filled.GraphicEq, "许可状态") { showMore = true }
            fileMode && fromHome -> PlayerAction(Icons.Filled.LibraryMusic, "音乐库", click = onBack)
            fileMode && snapshot.active -> PlayerAction(Icons.AutoMirrored.Filled.ArrowBack, "返回上一级", click = onBack)
            fileMode -> PlayerAction(Icons.Filled.FolderOpen, "选择其他文件", onReselect != null && !commandInFlight) {
                onReselect?.invoke()
            }
            else -> PlayerAction(Icons.Filled.SkipNext, "切换到$other", ready && snapshot.allows(TrialCommand.OTHER)) {
                sendTrialCommand(TrialCommand.OTHER)
            }
        },
        shortcut = queue ?: history,
        progress = playbackFraction(snapshot.positionMs, snapshot.durationMs),
        durationMs = snapshot.durationMs,
        coverUrl = coverUrl,
        playing = when {
            connectionError != null -> null
            primary == TrialCommand.PAUSE -> true
            primary == TrialCommand.START || primary == TrialCommand.RESUME -> false
            else -> null
        },
        timeLabel = if (detail == progress) progress else "$detail · $progress",
        onVolume = { showVolume = true },
        endAction = saves?.button ?: menu,
        rotaryEnabled = rotaryActive,
        rotaryVolumeFraction = localRotary.fraction,
        onRotaryVolumeStep = localRotary.step
    )
    LocalVolumePanel(showVolume, interactive) { showVolume = false }
    val isPlayPlay = activeDocument?.source == WatchSource.PLAYPLAY
    val coverBitmap = rememberSpotifyArtwork(coverUrl)
    val menuTitle = when {
        showReport -> "播放记录"
        isPlayPlay -> "歌曲操作"
        streamMode -> "在线音频"
        drmMode -> "Widevine"
        fileMode -> "本地文件"
        else -> "本地试听"
    }
    val menuColors = browseColors()
    val dangerColors = ChipDefaults.chipColors(
        backgroundColor = androidx.compose.ui.graphics.Color.Transparent,
        contentColor = SpotfurryColors.Danger,
        secondaryContentColor = SpotfurryColors.TextSecondary,
        iconColor = SpotfurryColors.Danger
    )
    PlayerMenu(
        visible = showMore || showReport,
        title = menuTitle,
        cover = if (!showReport && isPlayPlay) coverBitmap else null,
        onDismiss = {
            showMore = false
            showReport = false
        }
    ) {
        if (!showReport) {
            if (saves != null) item(key = "save") {
                Chip(
                    label = "加入歌单",
                    icon = Icons.Filled.AddCircleOutline.asPaintable(),
                    colors = menuColors,
                    onClick = {
                        showMore = false
                        saves.openLocations()
                    }
                )
            }
            if (queue != null) item(key = "queue") {
                Chip(
                    label = queue.label,
                    icon = queue.icon.asPaintable(),
                    colors = menuColors,
                    onClick = {
                        showMore = false
                        queue.click()
                    }
                )
            }
            if (onBrowse != null) item(key = "browse") {
                Chip(
                    label = "浏览音乐",
                    icon = Icons.Filled.Home.asPaintable(),
                    colors = menuColors,
                    onClick = {
                        showMore = false
                        onBrowse()
                    }
                )
            }
            if (localQueue != null) item(key = "stop") {
                // Stop the owning session even while switching, without waiting for controller extras.
                Chip(
                    label = "停止播放",
                    icon = Icons.Filled.Stop.asPaintable(),
                    colors = dangerColors,
                    onClick = {
                        showMore = false
                        watchPlayback.stop(localQueue.session)
                    }
                )
            }
            if (!isPlayPlay) item(key = "return") {
                Chip(
                    label = if (fromHome) "音乐库" else "返回上一级",
                    icon = Icons.AutoMirrored.Filled.ArrowBack.asPaintable(),
                    colors = menuColors,
                    onClick = {
                        showMore = false
                        onBack()
                    }
                )
            }
        }
        val showDiagnosticBanners = showReport || !isPlayPlay || connectionError != null ||
            snapshot.phase in setOf(TrialPhase.FAILED, TrialPhase.TIMEOUT, TrialPhase.HEADPHONES)
        if (showDiagnosticBanners) {
            if (isPlayPlay && !showReport) {
                val issue = when {
                    connectionError != null -> connectionError!!
                    snapshot.phase == TrialPhase.HEADPHONES -> "请检查蓝牙耳机连接或输出设置"
                    snapshot.phase == TrialPhase.TIMEOUT -> "播放准备超时，请重试"
                    else -> "播放失败，请稍后重试"
                }
                item(key = "issue") {
                    Text(
                        issue,
                        modifier = Modifier.fillMaxWidth(.86f),
                        textAlign = TextAlign.Center,
                        style = MaterialTheme.typography.bodySmall,
                        color = SpotfurryColors.Amber
                    )
                }
            } else {
                item(key = "status") {
                    val body = if (!fileMode) statusBody(snapshot, controller != null, connectionError) else when {
                        connectionError != null -> "本机媒体服务未连接，请重试"
                        queueNotice != null -> queueNotice
                        isPlayPlay -> "${activeDocument.track.artist} · $detail"
                        streamMode && snapshot.phase != TrialPhase.IDLE -> stream?.summary ?: detail
                        streamMode -> "${online?.label.orEmpty()} · 点播放后联网"
                        drmMode && snapshot.phase != TrialPhase.IDLE -> drmStep?.label ?: detail
                        snapshot.phase == TrialPhase.FAILED -> "无法读取或解码文件，请重新选择"
                        snapshot.phase == TrialPhase.HEADPHONES -> "请检查耳机与音频输出设置"
                        else -> "$detail · 本机音频"
                    }
                    InfoBanner(title = title, body = body, tone = statusBannerTone(snapshot, connectionError))
                }
                item(key = "report") {
                    val last = report
                    InfoBanner(
                        title = "最近一次播放",
                        body = last?.summary ?: "播放后可查看音频输出、切换次数和熄屏期间的进度。",
                        badge = last?.phase?.let {
                            when (it) {
                                TrialPhase.HEADPHONES -> "输出中断"
                                TrialPhase.FAILED -> "失败"
                                TrialPhase.TIMEOUT -> "超时"
                                else -> it.label
                            }
                        }
                    )
                }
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

private fun primaryLabel(command: TrialCommand, title: String): String = when (command) {
    TrialCommand.START -> "播放「$title」"
    TrialCommand.PAUSE -> "暂停"
    TrialCommand.RESUME -> "继续播放"
    TrialCommand.STOP -> "取消加载"
    TrialCommand.OTHER -> "切换样音"
}

private const val POSITION_POLL_INTERVAL_MS = 500L

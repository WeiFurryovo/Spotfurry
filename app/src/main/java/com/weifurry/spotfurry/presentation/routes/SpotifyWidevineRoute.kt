package com.weifurry.spotfurry.presentation.routes

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.wear.compose.foundation.lazy.TransformingLazyColumn
import androidx.wear.compose.foundation.lazy.rememberTransformingLazyColumnState
import androidx.wear.compose.material3.*
import androidx.wear.compose.material3.lazy.rememberTransformationSpec
import com.weifurry.spotfurry.audio.LocalAudioService
import com.weifurry.spotfurry.audio.LocalDocument
import com.weifurry.spotfurry.data.spotify.SpotifySession
import com.weifurry.spotfurry.diagnostics.WatchDrmProbe
import com.weifurry.spotfurry.diagnostics.WatchDrmReport
import com.weifurry.spotfurry.diagnostics.WidevineSessionStatus
import com.weifurry.spotfurry.diagnostics.ProvisionOutcome
import com.weifurry.spotfurry.diagnostics.canProvision
import com.weifurry.spotfurry.diagnostics.deviceProvisioner
import com.weifurry.spotfurry.playback.*
import com.weifurry.spotfurry.presentation.components.*
import com.weifurry.spotfurry.widevine.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun SpotifyWidevineRoute(
    session: SpotifySession, interactive: Boolean, onBack: () -> Unit, onPlayer: () -> Unit
) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val lifecycleState by lifecycle.currentStateFlow.collectAsState()
    val visible = interactive && lifecycleState.isAtLeast(Lifecycle.State.RESUMED)
    val active by watchPlayback.active.collectAsStateWithLifecycle()
    val lastStep by LocalAudioService.widevineStep.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    var report by remember { mutableStateOf<WatchDrmReport?>(null) }
    var testing by remember { mutableStateOf(false) }
    var result by remember { mutableStateOf<WidevineSessionStatus?>(null) }
    var online by remember { mutableStateOf<ProvisionOutcome?>(null) }
    var provisioning by remember { mutableStateOf<Job?>(null) }
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) { provisioning?.cancel() }
    LaunchedEffect(active?.id) {
        if (active != null) provisioning?.cancel()
    }
    var file by remember { mutableStateOf<LocalDocument?>(null) }
    var endpoint by remember { mutableStateOf("") }
    var confirmed by remember { mutableStateOf<WidevineInput?>(null) }
    val picker = rememberAudioPicker(mp4Only = true) { file = it }
    fun reset() {
        confirmed = null
        file = null
        endpoint = ""
    }
    fun available() = visible && lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) &&
        watchPlayback.active.value == null && !testing && provisioning == null && !picker.busy

    fun provision() {
        val epoch = watchPlayback.remoteEpoch ?: return
        if (!canProvision(result, !available())) return
        online = null
        result = null
        // Register the active job before a second tap or an immediate ON_STOP can arrive.
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            provisioning = currentCoroutineContext()[Job]
            try {
                val outcome = withContext(Dispatchers.IO) {
                    val context = currentCoroutineContext()
                    deviceProvisioner.run {
                        context.ensureActive()
                        if (watchPlayback.active.value != null) throw CancellationException("Playback started")
                    }
                }
                if (watchPlayback.remoteEpoch != epoch || !lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
                    return@launch
                }
                online = outcome
                result = (outcome as? ProvisionOutcome.Checked)?.status
            } finally {
                provisioning = null
            }
        }
    }

    val input = confirmed
    if (input != null && (active == null || active?.source == WatchSource.WIDEVINE)) {
        LocalAudioRoute(onBack = onBack, interactive = interactive, widevine = input, onReselect = ::reset)
        return
    }
    LaunchedEffect(visible, active?.id) {
        if (visible && active == null && report == null) report = withContext(Dispatchers.IO) { WatchDrmProbe.inspect() }
    }
    val access = remember(session, visible) { session.playbackAccess() }
    val spotify = spotifyWidevineAccess(access != Access.SIGN_IN)
    val chosen = file
    BackHandler(enabled = chosen != null) { reset() }
    val spec = rememberTransformationSpec()
    val list = key(chosen) { rememberTransformingLazyColumnState() }
    ScreenScaffold(scrollState = list, edgeButton = {
        EdgeButton(onClick = { if (chosen != null) reset() else onBack() }, buttonSize = EdgeButtonSize.ExtraSmall) { Text("返回") }
    }) { padding ->
        TransformingLazyColumn(state = list, contentPadding = padding) {
            item { ListHeader { Text(if (chosen == null) "Widevine" else "加密文件测试") } }
            if (chosen == null) {
                lastStep?.let { step ->
                    item { InfoBanner("上次加密文件测试", step.label) }
                }
            }
            if (active != null) {
                item { MenuTile("返回播放器", active?.source?.label, onClick = onPlayer, transformationSpec = spec) }
                item { InfoBanner("本机播放中", "停止当前播放后可重新测试。") }
            } else if (chosen != null && result == WidevineSessionStatus.READY) {
                item { InfoBanner(chosen.title, "仅供自有或已授权的加密 fMP4。请填写内容方的 HTTPS 许可地址，不要输入账号、令牌或 Spotify 链接。") }
                item {
                    BasicTextField(
                        value = endpoint, onValueChange = { if (it.length <= 512) endpoint = it.trim() },
                        modifier = Modifier.fillMaxWidth().background(Color(0xFF20342E), RoundedCornerShape(16.dp))
                            .padding(12.dp).semantics { contentDescription = "HTTPS 许可证地址" },
                        singleLine = true, textStyle = TextStyle(color = Color.White, fontSize = 13.sp),
                        cursorBrush = SolidColor(Color.White),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, autoCorrectEnabled = false),
                        decorationBox = { field ->
                            androidx.compose.foundation.layout.Box {
                                if (endpoint.isEmpty()) Text("https://")
                                field()
                            }
                        }
                    )
                }
                val candidate = WidevineInput.selected(chosen, endpoint)
                if (candidate == null) {
                    item { InfoBanner("许可地址", "仅限 HTTPS 域名与路径。不能包含查询参数、端口或凭据。") }
                } else {
                    item { InfoBanner("确认许可服务器", "${candidate.server.host}\n下一页手动点播放后，系统将向此域名发送许可证请求。需要已预配的设备。", BannerTone.WARNING) }
                    item {
                        MenuTile("确认并进入播放器", "不会自动播放", tone = TileTone.PRIMARY,
                            onClick = {
                                if (available() && file === chosen && endpoint == candidate.server.toString()) confirmed = candidate
                            }, transformationSpec = spec)
                    }
                }
                item { MenuTile("重新选择", onClick = ::reset, transformationSpec = spec) }
            } else {
                item { InfoBanner("Spotify · ${spotify.label}", "${access.label}\n${spotify.detail}") }
                item { InfoBanner("系统能力与 ABI", report?.summary() ?: "正在读取设备能力…") }
                if (provisioning != null) {
                    item { InfoBanner("正在预配 Widevine", "完成后会重新测试会话。请保持此页面打开。") }
                } else if (testing) {
                    item { InfoBanner("正在测试", "仅打开并关闭本机 DRM 会话") }
                } else if (report != null && !picker.busy) {
                    item {
                        MenuTile(if (result == null && online == null) "测试系统会话" else "重新测试会话", "离线 · 不请求许可证",
                            tone = TileTone.PRIMARY, onClick = {
                                val epoch = watchPlayback.remoteEpoch
                                if (available() && epoch != null) {
                                    testing = true
                                    online = null
                                    result = null
                                    scope.launch {
                                        try {
                                            val tested = withContext(Dispatchers.IO) { WatchDrmProbe.testSession() }
                                            if (lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) && watchPlayback.remoteEpoch == epoch) {
                                                result = tested
                                            }
                                        } finally { testing = false }
                                    }
                                }
                            }, transformationSpec = spec)
                    }
                }
                when (val outcome = online) {
                    is ProvisionOutcome.Failed -> item {
                        val code = outcome.code?.let { "HTTP $it\n" }.orEmpty()
                        InfoBanner("预配未完成", code + outcome.issue.message + "\n请先重新测试会话。", BannerTone.WARNING)
                    }
                    is ProvisionOutcome.Checked -> item {
                        val ready = outcome.status == WidevineSessionStatus.READY
                        val title = when {
                            ready && outcome.applied -> "预配成功"
                            ready -> "设备已就绪"
                            outcome.applied -> "会话复测未通过"
                            else -> outcome.status.label
                        }
                        val detail = when {
                            ready && outcome.applied -> "会话测试通过。Spotify 网页播放仍需账号授权和兼容的内核。"
                            ready -> "本机会话已可用，未发送预配请求。"
                            outcome.applied -> "系统已接收响应，复测结果为「${outcome.status.label}」。"
                            else -> outcome.status.detail
                        }
                        InfoBanner(title, detail, if (ready) BannerTone.SUCCESS else BannerTone.WARNING)
                    }
                    null -> result?.let { status ->
                        item { InfoBanner(status.label, status.detail, if (status == WidevineSessionStatus.READY) BannerTone.SUCCESS else BannerTone.WARNING) }
                    }
                }
                if (canProvision(result, testing || provisioning != null || picker.busy)) {
                    item { InfoBanner("设备证书预配", "点击下方按钮后，系统生成的设备请求将直接发往 Widevine 预配服务。无需 Spotify 登录，不会播放音乐。") }
                    item {
                        MenuTile("联网预配 Widevine", "完成后自动复测会话", tone = TileTone.PRIMARY,
                            onClick = ::provision, transformationSpec = spec)
                    }
                }
                if (canOpenProtectedFile(result, active != null)) {
                    item { SectionLabel("本机文件 · 独立测试") }
                    if (picker.busy) item { InfoBanner("检查文件", "等待系统文件选择器") }
                    else item {
                        MenuTile("选择加密 fMP4", "需要内容方许可地址", onClick = { if (available()) picker.open() }, transformationSpec = spec)
                    }
                    picker.error?.let { message -> item { InfoBanner("文件不可用", message, BannerTone.WARNING) } }
                }
            }
        }
    }
}

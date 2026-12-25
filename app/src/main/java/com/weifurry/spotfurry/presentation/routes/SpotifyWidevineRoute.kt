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
import com.weifurry.spotfurry.playback.*
import com.weifurry.spotfurry.presentation.components.*
import com.weifurry.spotfurry.widevine.*
import kotlinx.coroutines.Dispatchers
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
        watchPlayback.active.value == null && !testing && !picker.busy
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
                if (testing) {
                    item { InfoBanner("正在测试", "仅打开并关闭本机 DRM 会话") }
                } else if (report != null && !picker.busy) {
                    item {
                        MenuTile(if (result == null) "测试系统会话" else "重新测试会话", "离线 · 不请求许可证",
                            tone = TileTone.PRIMARY, onClick = {
                                val epoch = watchPlayback.remoteEpoch
                                if (available() && epoch != null) {
                                    testing = true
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
                result?.let { status ->
                    item { InfoBanner(status.label, status.detail, if (status == WidevineSessionStatus.READY) BannerTone.SUCCESS else BannerTone.WARNING) }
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

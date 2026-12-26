package com.weifurry.spotfurry.presentation.routes

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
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
import com.weifurry.spotfurry.playback.WatchSource
import com.weifurry.spotfurry.playback.watchPlayback
import com.weifurry.spotfurry.presentation.components.*
import com.weifurry.spotfurry.stream.OnlineInput
import com.weifurry.spotfurry.stream.StreamSample

@Composable
internal fun OnlineAudioRoute(
    interactive: Boolean, onBack: () -> Unit, onPlayer: () -> Unit, onWidevine: () -> Unit
) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val active by watchPlayback.active.collectAsStateWithLifecycle()
    var manual by remember { mutableStateOf(false) }
    var media by remember { mutableStateOf<String?>("") }
    var server by remember { mutableStateOf<String?>("") }
    var selected by remember { mutableStateOf<OnlineInput?>(null) }
    var confirmed by remember { mutableStateOf(false) }
    fun reset() {
        confirmed = false
        selected = null
        manual = false
        media = ""
        server = ""
    }
    val input = selected
    val session = active
    val last by LocalAudioService.streamReport.collectAsStateWithLifecycle()
    if (confirmed && input != null && (session == null || session.source == WatchSource.ONLINE)) {
        LocalAudioRoute(onBack = onBack, interactive = interactive, online = input, onReselect = ::reset)
        return
    }
    fun back() {
        when {
            session != null -> onBack()
            input != null -> selected = null
            manual -> reset()
            else -> onBack()
        }
    }
    BackHandler(enabled = session == null && (manual || input != null)) { back() }
    val spec = rememberTransformationSpec()
    val list = key(manual, input != null, session != null) { rememberTransformingLazyColumnState() }
    ScreenScaffold(scrollState = list, edgeButton = {
        EdgeButton(onClick = ::back, buttonSize = EdgeButtonSize.ExtraSmall) { Text("返回") }
    }) { padding ->
        TransformingLazyColumn(state = list, contentPadding = padding) {
            item { ListHeader { Text(if (session == null && input != null) "确认来源" else "在线音频") } }
            if (session != null) {
                item { MenuTile("返回播放器", session.source.label, onClick = onPlayer, transformationSpec = spec) }
                item { InfoBanner("本机播放中", "请先停止当前播放，再选择新来源。") }
            } else if (input != null) {
                val license = input.license
                val source = if (input.sample == null) "自有媒体" else "公开测试信号\n${input.title}"
                item { InfoBanner(input.label, "$source\n与 Spotify 无关。手动点播放后才会联网。") }
                item { InfoBanner("媒体域名", input.manifest.host) }
                if (input.sample == StreamSample.WIDEVINE) {
                    item { InfoBanner("DASH-IF 直播测试", "请保持系统时间准确。测试许可由 EZDRM 提供，无需填写地址。") }
                }
                if (license == null) {
                    item { InfoBanner("无 Widevine", "不会请求 Widevine 许可证。") }
                } else {
                    item { InfoBanner("许可域名", license.host, BannerTone.WARNING) }
                    item { InfoBanner("Widevine DRM", "播放时会向该域名提交系统生成的许可请求。不会自动预配设备。") }
                    item { MenuTile("系统预配", "打开 Widevine 检测", onClick = onWidevine, transformationSpec = spec) }
                }
                item {
                    MenuTile("确认并进入播放器", "不会自动播放", tone = TileTone.PRIMARY, onClick = {
                        if (interactive && lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) &&
                            watchPlayback.active.value == null && selected === input
                        ) confirmed = true
                    }, transformationSpec = spec)
                }
                item { MenuTile(if (manual) "修改地址" else "重新选择", onClick = ::back, transformationSpec = spec) }
            } else if (manual) {
                item { InfoBanner("自有媒体", "输入有权播放的 HTTPS 清单。分段须同域，无跳转。请勿输入凭据、查询参数或 Spotify 链接。") }
                item { SectionLabel("媒体 · .m3u8 或 .mpd") }
                item { AddressField("媒体地址", media) { media = it } }
                item { SectionLabel("Widevine 许可 · 选填") }
                item { AddressField("Widevine 许可地址", server) { server = it } }
                // A rejected license must not silently become an unprotected selection.
                val candidate = server?.let { OnlineInput.selected(media, it.ifEmpty { null }) }
                if (candidate == null) {
                    item { InfoBanner("请检查地址", "只允许 HTTPS 域名和路径。无 DRM 时请留空许可地址。") }
                } else {
                    item {
                        MenuTile("核对来源", candidate.label, tone = TileTone.PRIMARY, onClick = {
                            if (candidate.manifest.toString() == media && candidate.license?.toString().orEmpty() == server) {
                                selected = candidate
                            }
                        }, transformationSpec = spec)
                    }
                }
            } else {
                item { SectionLabel("公开测试信号") }
                StreamSample.entries.forEach { sample ->
                    item {
                        val stream = remember(sample) { sample.input() }
                        MenuTile(stream.label, stream.title + if (stream.license == null) " · 明文" else "",
                            onClick = { selected = stream }, transformationSpec = spec)
                    }
                }
                item { MenuTile("自有媒体", "输入 HTTPS 地址", onClick = { manual = true }, transformationSpec = spec) }
                last?.let { report -> item { InfoBanner("最近一次在线播放", report.summary) } }
                item { InfoBanner("手表在线播放", "先调低音量，逐个播放测试信号。无需登录 Spotify。") }
            }
        }
    }
}

@Composable
private fun AddressField(label: String, value: String?, onChange: (String?) -> Unit) {
    BasicTextField(
        value = value.orEmpty(),
        onValueChange = { text ->
            onChange(text.trim().takeIf { it.length <= 512 && it.none { c -> c in "@?#" } })
        },
        modifier = Modifier.fillMaxWidth().background(Color(0xFF20342E), RoundedCornerShape(16.dp))
            .padding(12.dp).semantics { contentDescription = label },
        singleLine = true, textStyle = TextStyle(color = Color.White, fontSize = 13.sp),
        cursorBrush = SolidColor(Color.White),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, autoCorrectEnabled = false),
        decorationBox = { field ->
            Box {
                if (value.isNullOrEmpty()) Text(if (value == null) "地址无效，请重填" else "https://")
                field()
            }
        }
    )
}

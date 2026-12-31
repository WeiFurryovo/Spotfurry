package com.weifurry.spotfurry.presentation.routes

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.filled.CheckBox
import androidx.compose.material.icons.filled.CheckBoxOutlineBlank
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.GraphicEq
import androidx.compose.material.icons.filled.Key
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material.icons.filled.QrCode2
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Warning
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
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
import com.weifurry.spotfurry.data.spotify.SpotifyPairingConfig
import com.weifurry.spotfurry.data.spotify.SpotifyPkce
import com.weifurry.spotfurry.data.spotify.SpotifySession
import com.weifurry.spotfurry.data.spotify.isValidPairingBackend
import com.weifurry.spotfurry.playplay.AndroidPlayPlayDesktopStore
import com.weifurry.spotfurry.playplay.DesktopPairingStartReply
import com.weifurry.spotfurry.playplay.DesktopPairingStatusReply
import com.weifurry.spotfurry.playplay.PlayPlayDesktopClient
import com.weifurry.spotfurry.playplay.PlayPlayNative
import com.weifurry.spotfurry.playplay.PlayPlayPreferences
import com.weifurry.spotfurry.playplay.PlayPlayStateBus
import com.weifurry.spotfurry.presentation.components.BannerTone
import com.weifurry.spotfurry.presentation.components.InfoBanner
import com.weifurry.spotfurry.presentation.components.MenuTile
import com.weifurry.spotfurry.presentation.components.QrCodeImage
import com.weifurry.spotfurry.presentation.components.SectionLabel
import com.weifurry.spotfurry.presentation.components.SmallIconBubble
import com.weifurry.spotfurry.presentation.components.StatusPill
import com.weifurry.spotfurry.presentation.components.TileTone
import com.weifurry.spotfurry.presentation.theme.SpotfurryColors
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first

private enum class PlayPlaySubView {
    SETTINGS,
    RISK_CONFIRM,
    PAIRING
}

@Composable
internal fun PlayPlaySettingsRoute(
    account: SpotifySession,
    onBack: () -> Unit
) {
    val context = LocalContext.current
    val store = remember(context) { AndroidPlayPlayDesktopStore(context) }
    val client = remember(store) { PlayPlayDesktopClient(store) }
    val config = remember(context) { SpotifyPairingConfig.fromResources(context) }
    val snapshot by PlayPlayStateBus.flow.collectAsStateWithLifecycle()
    val quality by PlayPlayPreferences.qualityFlow.collectAsStateWithLifecycle()
    val normalizationEnabled by PlayPlayPreferences.normalizationFlow.collectAsStateWithLifecycle()
    LaunchedEffect(store) {
        // Reopening settings is not a new login. Store changes already publish their revision.
        if (PlayPlayStateBus.flow.value.revision == 0L) PlayPlayStateBus.sync(store)
        PlayPlayPreferences.sync(context)
    }

    var subView by remember { mutableStateOf(PlayPlaySubView.SETTINGS) }

    when (subView) {
        PlayPlaySubView.SETTINGS -> {
            val listState = rememberTransformingLazyColumnState()
            val spec = rememberTransformationSpec()
            ScreenScaffold(
                scrollState = listState,
                edgeButton = {
                    EdgeButton(onClick = onBack, buttonSize = EdgeButtonSize.ExtraSmall) {
                        Text("返回")
                    }
                }
            ) { padding ->
                TransformingLazyColumn(state = listState, contentPadding = padding) {
                    item(key = "pp-header") {
                        ListHeader(
                            modifier = Modifier
                                .fillMaxWidth()
                                .transformedHeight(this, spec)
                                .minimumVerticalContentPadding(ListHeaderDefaults.minimumTopListContentPadding),
                            transformation = surfaceTransformation(spec)
                        ) {
                            Text("PlayPlay v5")
                        }
                    }
                    item(key = "pp-status") {
                        val nativeText = if (snapshot.nativeLoaded) "原生库已加载" else "原生库缺失"
                        val authText = if (snapshot.authorized) "Desktop 已授权" else "尚未 Desktop 授权"
                        InfoBanner(
                            title = if (snapshot.enabled) "PlayPlay v5 已开启" else "默认仅遥控（未开启）",
                            body = "$nativeText · $authText",
                            tone = if (snapshot.enabled && snapshot.authorized && snapshot.nativeLoaded) {
                                BannerTone.SUCCESS
                            } else {
                                BannerTone.NEUTRAL
                            }
                        )
                    }
                    item(key = "pp-toggle") {
                        MenuTile(
                            title = "使用 Desktop API (PlayPlay v5)",
                            subtitle = if (snapshot.enabled) "已开启 · 点击切回仅遥控" else "已关闭 · 开启前需确认封号风险",
                            icon = Icons.Filled.MusicNote,
                            tone = if (snapshot.enabled) TileTone.PRIMARY else TileTone.DEFAULT,
                            onClick = {
                                if (snapshot.enabled) {
                                    store.setEnabled(false)
                                } else {
                                    subView = PlayPlaySubView.RISK_CONFIRM
                                }
                            },
                            transformationSpec = spec
                        )
                    }
                    if (snapshot.enabled) {
                        item(key = "pp-section-audio") {
                            SectionLabel("播放设置")
                        }
                        item(key = "pp-quality") {
                            MenuTile(
                                title = "音频码率 · ${quality.label}",
                                subtitle = "${quality.subtitle}（点击切换）",
                                icon = Icons.Filled.GraphicEq,
                                tone = TileTone.DEFAULT,
                                onClick = { PlayPlayPreferences.setQuality(context, quality.next()) },
                                transformationSpec = spec
                            )
                        }
                        item(key = "pp-norm") {
                            MenuTile(
                                title = "音量均衡 (ReplayGain)",
                                subtitle = if (normalizationEnabled) "已开启 · 自动平衡曲目响度" else "已关闭 · 使用原始响度",
                                icon = Icons.AutoMirrored.Filled.VolumeUp,
                                tone = if (normalizationEnabled) TileTone.PRIMARY else TileTone.DEFAULT,
                                onClick = {
                                    PlayPlayPreferences.setNormalizationEnabled(context, !normalizationEnabled)
                                },
                                transformationSpec = spec
                            )
                        }
                        item(key = "pp-section-auth") {
                            SectionLabel("Desktop 授权")
                        }
                        item(key = "pp-pair") {
                            MenuTile(
                                title = if (snapshot.authorized) "重新扫码授权 / 导入凭据" else "扫码授权 / 导入桌面凭据",
                                subtitle = "手机粘贴 127.0.0.1 回调或导入 JSON",
                                icon = Icons.Filled.QrCode2,
                                tone = if (snapshot.authorized) TileTone.DEFAULT else TileTone.PRIMARY,
                                onClick = { subView = PlayPlaySubView.PAIRING },
                                transformationSpec = spec
                            )
                        }
                    }
                    if (snapshot.authorized) {
                        item(key = "pp-clear") {
                            MenuTile(
                                title = "清除 Desktop 授权",
                                subtitle = "不影响现有 Web 遥控登录",
                                icon = Icons.Filled.Delete,
                                tone = TileTone.SUBTLE,
                                onClick = { store.clearCredentials() },
                                transformationSpec = spec
                            )
                        }
                    }
                    item(key = "pp-note") {
                        InfoBanner(
                            title = "说明",
                            body = "开启并授权后，在 Spotify 音乐库点选歌曲会出现「在手表上播放」，由本机纯 Rust 解密 Ogg Vorbis 播放，不依赖 Widevine。",
                            tone = BannerTone.NEUTRAL
                        )
                    }
                }
            }
        }

        PlayPlaySubView.RISK_CONFIRM -> {
            var acknowledged by remember { mutableStateOf(false) }
            val listState = rememberTransformingLazyColumnState()
            val spec = rememberTransformationSpec()
            ScreenScaffold(
                scrollState = listState,
                edgeButton = {
                    EdgeButton(
                        onClick = { subView = PlayPlaySubView.SETTINGS },
                        buttonSize = EdgeButtonSize.ExtraSmall
                    ) {
                        Text("取消")
                    }
                }
            ) { padding ->
                TransformingLazyColumn(state = listState, contentPadding = padding) {
                    item(key = "risk-header") {
                        ListHeader(
                            modifier = Modifier
                                .fillMaxWidth()
                                .transformedHeight(this, spec)
                                .minimumVerticalContentPadding(ListHeaderDefaults.minimumTopListContentPadding),
                            transformation = surfaceTransformation(spec)
                        ) {
                            Text("风险确认")
                        }
                    }
                    item(key = "risk-banner") {
                        InfoBanner(
                            title = "非官方 Desktop 协议警告",
                            body = "使用 Desktop API (PlayPlay v5) 属于非官方协议调用，可能违反 Spotify 服务条款并存在封号风险，建议使用小号。",
                            tone = BannerTone.WARNING
                        )
                    }
                    item(key = "risk-checkbox") {
                        MenuTile(
                            title = "我已知晓并自愿承担封号风险",
                            subtitle = if (acknowledged) "已勾选" else "点击勾选以解锁确认切换",
                            icon = if (acknowledged) Icons.Filled.CheckBox else Icons.Filled.CheckBoxOutlineBlank,
                            tone = if (acknowledged) TileTone.PRIMARY else TileTone.DEFAULT,
                            onClick = { acknowledged = !acknowledged },
                            transformationSpec = spec
                        )
                    }
                    item(key = "risk-confirm") {
                        MenuTile(
                            title = "确认切换为 PlayPlay v5",
                            subtitle = if (acknowledged) {
                                if (snapshot.authorized) "将立即生效" else "确认后前往扫码授权"
                            } else {
                                "请先勾选上方风险确认"
                            },
                            icon = Icons.Filled.Warning,
                            tone = if (acknowledged) TileTone.PRIMARY else TileTone.SUBTLE,
                            onClick = {
                                if (acknowledged) {
                                    store.setEnabled(true)
                                    subView = if (snapshot.authorized) {
                                        PlayPlaySubView.SETTINGS
                                    } else {
                                        PlayPlaySubView.PAIRING
                                    }
                                }
                            },
                            transformationSpec = spec
                        )
                    }
                }
            }
        }

        PlayPlaySubView.PAIRING -> {
            PlayPlayDesktopPairingView(
                config = config,
                account = account,
                client = client,
                onDone = { subView = PlayPlaySubView.SETTINGS },
                onBack = { subView = PlayPlaySubView.SETTINGS }
            )
        }
    }
}

@Composable
private fun PlayPlayDesktopPairingView(
    config: SpotifyPairingConfig,
    account: SpotifySession,
    client: PlayPlayDesktopClient,
    onDone: () -> Unit,
    onBack: () -> Unit
) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var attempt by remember { mutableIntStateOf(0) }
    val pkce = remember(attempt) { SpotifyPkce() }
    var session by remember(attempt) { mutableStateOf<DesktopPairingStartReply?>(null) }
    var handedOff by remember(attempt) { mutableStateOf<DesktopPairingStatusReply?>(null) }
    var exchanging by remember(attempt) { mutableStateOf(false) }
    var error by remember(attempt) { mutableStateOf<String?>(null) }
    var completed by remember(attempt) { mutableStateOf(false) }

    val id = attempt
    fun current() = id == attempt && !completed && error == null

    LaunchedEffect(config, id) {
        if (session != null || !current()) return@LaunchedEffect
        if (!PlayPlayNative.isAvailable) {
            error = "当前构建缺少 PlayPlay 原生库"
            return@LaunchedEffect
        }
        if (!isValidPairingBackend(config.authBaseUrl)) {
            error = "请配置 HTTPS 配对服务"
            return@LaunchedEffect
        }
        lifecycle.currentStateFlow.first { it.isAtLeast(Lifecycle.State.STARTED) }
        if (!current()) return@LaunchedEffect
        client.startDesktopPairing(config.authBaseUrl, pkce.challenge)
            .onSuccess { if (current()) session = it }
            .onFailure {
                if (current()) {
                    error = "无法创建 Desktop 配对会话，请确认 SpotfurryAuth 已更新"
                }
            }
    }

    LaunchedEffect(session, id) {
        val active = session ?: return@LaunchedEffect
        if (handedOff != null || completed || error != null) return@LaunchedEffect
        val remaining = active.expiresAt - System.currentTimeMillis()
        if (remaining > 0L) delay(remaining)
        if (id == attempt && handedOff == null && !completed && error == null) {
            error = "配对二维码已过期，请刷新"
        }
    }

    LaunchedEffect(lifecycle, session, id) {
        val active = session ?: return@LaunchedEffect
        if (handedOff != null || !current()) return@LaunchedEffect
        var failures = 0
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            while (current() && handedOff == null) {
                if (System.currentTimeMillis() >= active.expiresAt) {
                    error = "配对二维码已过期，请刷新"
                    return@repeatOnLifecycle
                }
                delay(active.pollAfterMs.coerceAtLeast(1_500L))
                if (!current() || handedOff != null) return@repeatOnLifecycle
                val reply = client.checkDesktopPairingStatus(
                    config.authBaseUrl,
                    active.sessionId,
                    active.watchSecret
                )
                currentCoroutineContext().ensureActive()
                if (!current() || handedOff != null) return@repeatOnLifecycle
                reply.onSuccess { status ->
                    failures = 0
                    when (status.status) {
                        "authorized" -> {
                            exchanging = true
                            handedOff = status
                            return@repeatOnLifecycle
                        }
                        "expired" -> {
                            error = "配对二维码已过期，请刷新"
                            return@repeatOnLifecycle
                        }
                        "failed" -> {
                            error = status.error ?: "Desktop 配对失败，请重试"
                            return@repeatOnLifecycle
                        }
                    }
                }.onFailure {
                    if (++failures >= 3) {
                        error = "网络轮询中断，请刷新重试"
                        return@repeatOnLifecycle
                    }
                }
            }
        }
    }

    LaunchedEffect(handedOff, id) {
        val reply = handedOff ?: return@LaunchedEffect
        if (completed || id != attempt) return@LaunchedEffect
        client.completeDesktopPairing(reply, pkce.verifier, account.accountGeneration())
            .onSuccess {
                if (id == attempt) {
                    completed = true
                    exchanging = false
                    onDone()
                }
            }
            .onFailure { failure ->
                if (id == attempt) {
                    exchanging = false
                    error = failure.message?.take(80) ?: "换取 Desktop 令牌失败"
                }
            }
    }

    BoxWithConstraints(
        modifier = Modifier.fillMaxSize().background(SpotfurryColors.OledBlack),
        contentAlignment = Alignment.Center
    ) {
        val diameter = minOf(maxWidth, maxHeight)
        val qrSize = (diameter * 0.48f).coerceIn(88.dp, 136.dp)
        Column(
            modifier = Modifier
                .fillMaxWidth(0.8f)
                .verticalScroll(rememberScrollState())
                .padding(vertical = 20.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text(
                text = "PlayPlay Desktop 授权",
                color = SpotfurryColors.TextPrimary,
                fontSize = 13.sp,
                fontWeight = FontWeight.SemiBold,
                textAlign = TextAlign.Center
            )
            when {
                exchanging -> {
                    StatusPill(text = "正在换取 DPoP 令牌…", active = true)
                }
                error != null -> {
                    Text(
                        text = error!!,
                        color = SpotfurryColors.Danger,
                        fontSize = 11.sp,
                        textAlign = TextAlign.Center
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        SmallIconBubble(
                            icon = Icons.Filled.Refresh,
                            onClick = { attempt++ },
                            contentDescription = "刷新二维码"
                        )
                        SmallIconBubble(
                            icon = Icons.AutoMirrored.Filled.ArrowBack,
                            onClick = onBack,
                            contentDescription = "返回"
                        )
                    }
                }
                session != null -> {
                    val active = session!!
                    QrCodeImage(
                        content = active.pairUrl,
                        contentDescription = "PlayPlay Desktop 授权二维码",
                        modifier = Modifier.size(qrSize)
                    )
                    Text(
                        text = "配对码 ${active.code}",
                        color = SpotfurryColors.EmeraldSoft,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Bold
                    )
                    Text(
                        text = "手机扫码打开引导页，粘贴回调链接或导入桌面凭据 JSON",
                        color = SpotfurryColors.TextSecondary,
                        fontSize = 10.sp,
                        textAlign = TextAlign.Center
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        SmallIconBubble(
                            icon = Icons.Filled.Refresh,
                            onClick = { attempt++ },
                            contentDescription = "刷新二维码"
                        )
                        SmallIconBubble(
                            icon = Icons.AutoMirrored.Filled.ArrowBack,
                            onClick = onBack,
                            contentDescription = "返回"
                        )
                    }
                }
                else -> {
                    StatusPill(text = "正在生成二维码…", active = false)
                }
            }
        }
    }
}

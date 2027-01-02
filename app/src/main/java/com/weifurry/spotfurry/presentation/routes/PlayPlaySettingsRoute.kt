@file:OptIn(com.google.android.horologist.annotations.ExperimentalHorologistApi::class)

package com.weifurry.spotfurry.presentation.routes

import androidx.compose.foundation.background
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
import androidx.compose.material.icons.filled.CheckBox
import androidx.compose.material.icons.filled.CheckBoxOutlineBlank
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material.icons.filled.QrCode2
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Warning
import androidx.compose.runtime.Composable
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
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import androidx.wear.compose.material.ChipDefaults
import androidx.wear.compose.material3.ScreenScaffold
import androidx.wear.compose.material3.Text
import com.google.android.horologist.compose.layout.ScalingLazyColumn
import com.google.android.horologist.compose.material.Chip
import com.google.android.horologist.images.base.paintable.ImageVectorPaintable.Companion.asPaintable
import com.weifurry.spotfurry.data.spotify.SpotifyPairingConfig
import com.weifurry.spotfurry.data.spotify.SpotifyPkce
import com.weifurry.spotfurry.data.spotify.SpotifySession
import com.weifurry.spotfurry.data.spotify.isValidPairingBackend
import com.weifurry.spotfurry.playplay.AndroidPlayPlayDesktopStore
import com.weifurry.spotfurry.playplay.DesktopPairingStartReply
import com.weifurry.spotfurry.playplay.DesktopPairingStatusReply
import com.weifurry.spotfurry.playplay.PlayPlayDesktopClient
import com.weifurry.spotfurry.playplay.PlayPlayNative
import com.weifurry.spotfurry.playplay.PlayPlayStateBus
import com.weifurry.spotfurry.presentation.components.QrCodeImage
import com.weifurry.spotfurry.presentation.components.SmallIconBubble
import com.weifurry.spotfurry.presentation.components.StatusPill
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
    LaunchedEffect(store) {
        if (PlayPlayStateBus.flow.value.revision == 0L) PlayPlayStateBus.sync(store)
    }

    var subView by remember { mutableStateOf(PlayPlaySubView.SETTINGS) }

    when (subView) {
        PlayPlaySubView.SETTINGS -> {
            val column = rememberBrowseColumn()
            ScreenScaffold(scrollState = column.state, timeText = {}) {
                ScalingLazyColumn(column, Modifier.background(SpotfurryColors.OledBlack)) {
                    item(key = "pp-header") { BrowseHeading("本机播放") }
                    item(key = "pp-status") {
                        val status = when {
                            !snapshot.nativeLoaded -> "原生库缺失"
                            snapshot.enabled && snapshot.authorized -> "PlayPlay v5 · 已授权"
                            snapshot.enabled -> "PlayPlay v5 · 待扫码授权"
                            else -> "已关闭 · 仅遥控模式"
                        }
                        Text(
                            text = status,
                            modifier = Modifier.fillMaxWidth(.88f).padding(bottom = 4.dp),
                            color = if (snapshot.enabled && snapshot.authorized && snapshot.nativeLoaded) {
                                SpotfurryColors.EmeraldSoft
                            } else {
                                SpotfurryColors.TextSecondary
                            },
                            fontSize = 12.sp,
                            textAlign = TextAlign.Center
                        )
                    }
                    item(key = "pp-toggle") {
                        Chip(
                            label = "PlayPlay v5 本机播放",
                            secondaryLabel = if (snapshot.enabled) "已开启" else "点击开启",
                            icon = Icons.Filled.MusicNote.asPaintable(),
                            modifier = Modifier.fillMaxWidth(.94f),
                            colors = pillChipColors(active = snapshot.enabled),
                            onClick = {
                                if (snapshot.enabled) store.setEnabled(false)
                                else subView = PlayPlaySubView.RISK_CONFIRM
                            }
                        )
                    }
                    if (snapshot.enabled) {
                        item(key = "pp-pair") {
                            Chip(
                                label = if (snapshot.authorized) "重新扫码授权" else "扫码授权 / 导入凭据",
                                icon = Icons.Filled.QrCode2.asPaintable(),
                                modifier = Modifier.fillMaxWidth(.94f),
                                colors = pillChipColors(active = !snapshot.authorized),
                                onClick = { subView = PlayPlaySubView.PAIRING }
                            )
                        }
                    }
                    if (snapshot.authorized) {
                        item(key = "pp-clear") {
                            Box(Modifier.padding(top = 8.dp)) {
                                OutlinedPillButton("清除授权", { store.clearCredentials() })
                            }
                        }
                    }
                }
            }
        }

        PlayPlaySubView.RISK_CONFIRM -> {
            var acknowledged by remember { mutableStateOf(false) }
            val column = rememberBrowseColumn()
            ScreenScaffold(scrollState = column.state, timeText = {}) {
                ScalingLazyColumn(column, Modifier.background(SpotfurryColors.OledBlack)) {
                    item(key = "risk-header") { BrowseHeading("风险确认") }
                    item(key = "risk-body") {
                        Text(
                            text = "PlayPlay v5 属于非官方 Desktop 协议调用，可能违反服务条款，建议使用小号。",
                            modifier = Modifier.fillMaxWidth(.88f).padding(bottom = 4.dp),
                            color = SpotfurryColors.Amber,
                            fontSize = 11.5.sp,
                            lineHeight = 15.sp,
                            textAlign = TextAlign.Center
                        )
                    }
                    item(key = "risk-checkbox") {
                        Chip(
                            label = "我已知晓并自愿承担风险",
                            icon = (if (acknowledged) Icons.Filled.CheckBox else Icons.Filled.CheckBoxOutlineBlank).asPaintable(),
                            modifier = Modifier.fillMaxWidth(.94f),
                            colors = pillChipColors(active = acknowledged),
                            onClick = { acknowledged = !acknowledged }
                        )
                    }
                    item(key = "risk-confirm") {
                        Chip(
                            label = "确认开启",
                            icon = Icons.Filled.Warning.asPaintable(),
                            enabled = acknowledged,
                            modifier = Modifier.fillMaxWidth(.94f),
                            colors = ChipDefaults.chipColors(
                                backgroundColor = SpotfurryColors.Emerald,
                                contentColor = Color.Black,
                                iconColor = Color.Black,
                                disabledBackgroundColor = SpotfurryColors.PillDark,
                                disabledContentColor = SpotfurryColors.TextSecondary,
                                disabledIconColor = SpotfurryColors.TextSecondary
                            ),
                            onClick = {
                                if (acknowledged) {
                                    store.setEnabled(true)
                                    subView = if (snapshot.authorized) PlayPlaySubView.SETTINGS else PlayPlaySubView.PAIRING
                                }
                            }
                        )
                    }
                    item(key = "risk-cancel") {
                        Box(Modifier.padding(top = 6.dp)) {
                            OutlinedPillButton("取消", { subView = PlayPlaySubView.SETTINGS })
                        }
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
                    error = "无法创建配对会话，请稍后重试"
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
                            error = status.error ?: "配对失败，请重试"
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
                    error = failure.message?.take(80) ?: "换取令牌失败"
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
                .fillMaxWidth(0.82f)
                .verticalScroll(rememberScrollState())
                .padding(vertical = 18.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text(
                text = "手机扫码授权",
                color = Color.White,
                fontSize = 14.sp,
                fontWeight = FontWeight.Bold,
                textAlign = TextAlign.Center
            )
            when {
                exchanging -> StatusPill(text = "正在完成授权…", active = true)
                error != null -> {
                    Text(
                        text = error!!,
                        color = SpotfurryColors.Danger,
                        fontSize = 11.5.sp,
                        textAlign = TextAlign.Center
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        SmallIconBubble(Icons.Filled.Refresh, { attempt++ }, "刷新二维码")
                        SmallIconBubble(Icons.AutoMirrored.Filled.ArrowBack, onBack, "返回")
                    }
                }
                session != null -> {
                    val active = session!!
                    Box(
                        Modifier.clip(RoundedCornerShape(12.dp)).background(Color.White).padding(7.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        QrCodeImage(
                            content = active.pairUrl,
                            contentDescription = "PlayPlay 授权二维码",
                            modifier = Modifier.size(qrSize)
                        )
                    }
                    Text(
                        text = "配对码 ${active.code}",
                        color = SpotfurryColors.EmeraldSoft,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Bold
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        SmallIconBubble(Icons.Filled.Refresh, { attempt++ }, "刷新二维码")
                        SmallIconBubble(Icons.AutoMirrored.Filled.ArrowBack, onBack, "返回")
                    }
                }
                else -> StatusPill(text = "正在生成二维码…", active = false)
            }
        }
    }
}

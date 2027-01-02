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
import androidx.compose.material.icons.filled.Devices
import androidx.compose.material.icons.filled.QrCode2
import androidx.compose.material.icons.filled.Refresh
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import androidx.wear.compose.material.ChipDefaults
import androidx.wear.compose.material3.ScreenScaffold
import androidx.wear.compose.material3.Text
import com.google.android.horologist.compose.layout.ScalingLazyColumn
import com.google.android.horologist.compose.material.Chip
import com.google.android.horologist.images.base.paintable.ImageVectorPaintable.Companion.asPaintable
import com.weifurry.spotfurry.data.spotify.SpotifyPairingClient
import com.weifurry.spotfurry.data.spotify.SpotifyPairingConfig
import com.weifurry.spotfurry.data.spotify.SpotifyPairingStartResponse
import com.weifurry.spotfurry.data.spotify.SpotifyPkce
import com.weifurry.spotfurry.data.spotify.SpotifySession
import com.weifurry.spotfurry.data.spotify.SpotifySessionException
import com.weifurry.spotfurry.data.spotify.acceptPairing
import com.weifurry.spotfurry.data.spotify.canRetryStatus
import com.weifurry.spotfurry.data.spotify.isValidPairingBackend
import com.weifurry.spotfurry.data.spotify.loginHint
import com.weifurry.spotfurry.data.spotify.needsHealthCheck
import com.weifurry.spotfurry.data.spotify.offerShortLogin
import com.weifurry.spotfurry.data.spotify.pairingHint
import com.weifurry.spotfurry.data.spotify.spotifyAlbumHint
import com.weifurry.spotfurry.data.spotify.validationHint
import com.weifurry.spotfurry.playback.Access
import com.weifurry.spotfurry.playback.playbackAccess
import com.weifurry.spotfurry.presentation.components.QrCodeImage
import com.weifurry.spotfurry.presentation.components.SmallIconBubble
import com.weifurry.spotfurry.presentation.theme.SpotfurryColors
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first

@Composable
internal fun SpotifyAccountRoute(
    account: SpotifySession,
    onUseRemote: () -> Unit,
    onDisconnect: () -> Unit,
    onBack: () -> Unit
) {
    val context = LocalContext.current
    val config = remember(context) { SpotifyPairingConfig.fromResources(context) }
    var signedIn by remember(account) { mutableStateOf(account.hasSession()) }
    var reauthorize by remember { mutableStateOf(false) }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        signedIn = account.hasSession()
    }

    if (signedIn && !reauthorize) {
        val column = rememberBrowseColumn()
        ScreenScaffold(scrollState = column.state, timeText = {}) {
            ScalingLazyColumn(column, Modifier.background(SpotfurryColors.OledBlack)) {
                item(key = "header") { BrowseHeading("Spotify 账号") }
                if (account.hasSession()) {
                    val access = account.playbackAccess()
                    item(key = "status") {
                        val note = if (account.canRefresh()) "自动续期已启用" else "短期登录"
                        Text(
                            text = "$note · ${access.label}",
                            modifier = Modifier.fillMaxWidth(.88f).padding(bottom = 4.dp),
                            color = if (access == Access.GRANTED) SpotfurryColors.EmeraldSoft else SpotfurryColors.Amber,
                            fontSize = 12.sp,
                            textAlign = TextAlign.Center
                        )
                    }
                    item(key = "remote") {
                        Chip(
                            label = if (access == Access.GRANTED) "Web 账号遥控" else "查看播放状态",
                            icon = Icons.Filled.Devices.asPaintable(),
                            modifier = Modifier.fillMaxWidth(.94f),
                            colors = pillChipColors(active = true),
                            onClick = {
                                signedIn = account.hasSession()
                                if (signedIn) onUseRemote()
                            }
                        )
                    }
                } else {
                    item(key = "expired") {
                        Text(
                            text = SpotifySessionException("EXPIRED").spotifyAlbumHint(),
                            modifier = Modifier.fillMaxWidth(.88f),
                            color = SpotfurryColors.Amber,
                            fontSize = 12.sp,
                            textAlign = TextAlign.Center
                        )
                    }
                }
                item(key = "reauth") {
                    Chip(
                        label = "重新授权",
                        icon = Icons.Filled.QrCode2.asPaintable(),
                        modifier = Modifier.fillMaxWidth(.94f),
                        colors = pillChipColors(),
                        onClick = { reauthorize = true }
                    )
                }
                item(key = "logout") {
                    Box(Modifier.padding(top = 8.dp)) {
                        OutlinedPillButton("退出登录", onDisconnect)
                    }
                }
            }
        }
    } else {
        BoxWithConstraints(
            modifier = Modifier.fillMaxSize().background(SpotfurryColors.OledBlack),
            contentAlignment = Alignment.Center
        ) {
            val screen = minOf(maxWidth, maxHeight)
            SpotifyPairingRoute(
                config = config,
                account = account,
                onAuthorized = {
                    reauthorize = false
                    signedIn = account.hasSession()
                    if (!signedIn) onBack()
                },
                onBack = {
                    if (reauthorize && signedIn) reauthorize = false else onBack()
                },
                diameter = screen.value.toInt()
            )
        }
    }
}

@Composable
private fun SpotifyPairingRoute(
    config: SpotifyPairingConfig,
    account: SpotifySession,
    onAuthorized: () -> Unit,
    onBack: () -> Unit,
    diameter: Int
) {
    val client = remember { SpotifyPairingClient() }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var attempt by remember { mutableIntStateOf(0) }
    var shortAttempt by remember { mutableIntStateOf(-1) }
    val shortLogin = shortAttempt == attempt
    val pkce = remember(attempt) { if (shortLogin) null else SpotifyPkce() }
    var legacyConfirmed by remember(attempt) { mutableStateOf(shortLogin) }
    var offerShort by remember(attempt) { mutableStateOf(false) }
    var confirmShort by remember(attempt) { mutableStateOf(false) }
    var exchanging by remember(attempt) { mutableStateOf(false) }
    var session by remember(attempt) { mutableStateOf<SpotifyPairingStartResponse?>(null) }
    var error by remember(attempt) { mutableStateOf<String?>(null) }
    var completed by remember(attempt) { mutableStateOf(false) }
    var warning by remember(attempt) { mutableStateOf<String?>(null) }
    var checkBackend by remember(attempt) { mutableStateOf(false) }
    var health by remember(attempt) { mutableStateOf<String?>(null) }

    LaunchedEffect(config, lifecycle, attempt, checkBackend) {
        if (!checkBackend) return@LaunchedEffect
        val id = attempt
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            if (completed || id != attempt || health != null) return@repeatOnLifecycle
            val outcome = client.checkHealth(config.authBaseUrl)
            currentCoroutineContext().ensureActive()
            if (!completed && id == attempt) health = outcome
        }
    }

    val id = attempt
    val lifecycleState by lifecycle.currentStateFlow.collectAsState()
    fun current() = id == attempt && !completed && error == null
    LaunchedEffect(config, id) {
        if (session != null || !current()) return@LaunchedEffect
        if (!isValidPairingBackend(config.authBaseUrl)) {
            error = "请配置 HTTPS 配对服务"
            return@LaunchedEffect
        }
        lifecycle.currentStateFlow.first { it.isAtLeast(Lifecycle.State.STARTED) }
        if (!current()) return@LaunchedEffect
        if (shortLogin && !account.canStartShortLogin()) {
            error = "已保护原有登录，请使用自动续期登录"
            return@LaunchedEffect
        }
        val result = client.startPairing(config.authBaseUrl, pkce?.challenge)
        currentCoroutineContext().ensureActive()
        if (!current()) return@LaunchedEffect
        val created = result.getOrElse {
            error = "创建失败 · S1\n${it.pairingHint()}"
            checkBackend = it.needsHealthCheck()
            return@LaunchedEffect
        }
        created.validationHint()?.let {
            error = "会话无效 · S2\n$it"
            return@LaunchedEffect
        }
        if (shortLogin && created.pkce) {
            error = "S2 · 登录方式不匹配，请刷新"
            return@LaunchedEffect
        }
        session = created
    }

    val waitingLegacy = session?.pkce == false && !legacyConfirmed && current()
    val pending = session?.takeIf { current() && !exchanging }
    var handedOff by remember(attempt) {
        mutableStateOf<com.weifurry.spotfurry.data.spotify.SpotifyPairingStatusResponse?>(null)
    }
    val reply = handedOff
    if (reply != null) {
        LaunchedEffect(id, reply) {
            val withPkce = session?.pkce == true
            val outcome = account.acceptPairing(reply, withPkce, pkce?.verifier.orEmpty(), legacyConfirmed)
            currentCoroutineContext().ensureActive()
            if (!current()) return@LaunchedEffect
            handedOff = null
            session = null
            exchanging = false
            if (outcome.isFailure) {
                val failure = outcome.exceptionOrNull()!!
                offerShort = withPkce && account.offerShortLogin(failure)
                error = failure.loginHint()
            } else {
                completed = true
                onAuthorized()
            }
        }
    }
    if (pending != null) {
        fun isPending() = current() && !exchanging && session === pending
        LaunchedEffect(id, pending) {
            while (isPending()) {
                val remaining = pending.expiresAt - System.currentTimeMillis()
                if (remaining <= 0) {
                    error = "二维码已过期，请刷新"
                    session = null
                    break
                }
                delay(remaining.coerceAtMost(30_000L))
            }
        }
        LaunchedEffect(config, lifecycle, id, pending, waitingLegacy) {
            if (waitingLegacy) return@LaunchedEffect
            var failures = 0
            while (isPending()) {
                lifecycle.currentStateFlow.first { it.isAtLeast(Lifecycle.State.RESUMED) }
                if (!isPending()) break
                val remaining = pending.expiresAt - System.currentTimeMillis()
                if (remaining <= 0) {
                    error = "等待超时，请核对表上时间"
                    session = null
                    break
                }
                val interval = pending.pollAfterMs.coerceAtLeast(1_000).toLong()
                delay(minOf(interval * (1 + failures), remaining))
                if (!isPending()) break
                if (!lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) continue
                if (System.currentTimeMillis() >= pending.expiresAt) continue
                val result = client.checkStatus(config.authBaseUrl, pending.sessionId, pending.watchSecret)
                currentCoroutineContext().ensureActive()
                if (!isPending()) break
                val failure = result.exceptionOrNull()
                if (failure != null) {
                    if (failure.canRetryStatus() && failures < 2) {
                        failures++
                        warning = "网络波动 · 重试 $failures/2"
                        continue
                    }
                    error = "查询失败\n${failure.pairingHint()}"
                    checkBackend = failure.needsHealthCheck()
                    session = null
                    break
                }
                warning = null
                failures = 0
                val status = result.getOrThrow()
                val deadline = minOf(pending.expiresAt, status.expiresAt ?: pending.expiresAt)
                when {
                    status.status == "expired" -> error = "配对已失效，请刷新"
                    deadline <= System.currentTimeMillis() -> error = "等待超时，请核对表上时间"
                    status.status == "failed" && status.error == "L502" -> error = "短期登录失败，请刷新"
                    !status.error.isNullOrBlank() -> error = "配对失败，请刷新"
                    status.status == "pending" -> {
                        if (deadline < pending.expiresAt) session = pending.copy(expiresAt = deadline)
                        continue
                    }
                    status.status == "authorized" -> {
                        exchanging = true
                        handedOff = status
                        break
                    }
                    else -> error = "配对状态异常，请刷新"
                }
                session = null
                break
            }
        }
    }
    if (!lifecycleState.isAtLeast(Lifecycle.State.STARTED) || completed) return
    val qrSize = (diameter - 124).coerceIn(78, 124).dp
    val visible = pending?.takeIf { it.expiresAt > System.currentTimeMillis() }
    val scrollState = androidx.compose.runtime.key(id, confirmShort, error != null) { rememberScrollState() }
    Column(
        modifier = Modifier.fillMaxWidth(0.82f).verticalScroll(scrollState).padding(vertical = 14.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        Caption(
            text = when {
                confirmShort -> "短期登录"
                error != null -> "配对失败"
                exchanging -> "完成授权"
                visible?.pkce == false -> "短期登录"
                else -> "手机扫码"
            },
            emphasis = true,
            color = if (!confirmShort && error != null) SpotfurryColors.Danger else Color.White
        )
        if (confirmShort) {
            Caption("将由配对服务换取临时令牌，不能自动续期。")
            Chip(
                label = "确认并生成新码",
                onClick = {
                    if (id == attempt && !completed && confirmShort && offerShort) {
                        shortAttempt = id + 1
                        attempt++
                    }
                },
                modifier = Modifier.fillMaxWidth(),
                colors = ChipDefaults.chipColors(backgroundColor = SpotfurryColors.Emerald, contentColor = Color.Black)
            )
            OutlinedPillButton("取消", { confirmShort = false })
        } else if (exchanging) {
            Caption(if (session?.pkce == true) "正在连接 Spotify…" else "正在保存登录…")
        } else if (waitingLegacy) {
            Caption("旧版配对服务，仅支持短期登录。")
            if (!account.canStartShortLogin()) {
                Caption("已保护原有登录，请使用自动续期登录。")
            } else {
                Chip(
                    label = "使用短期登录",
                    onClick = { legacyConfirmed = true },
                    modifier = Modifier.fillMaxWidth(),
                    colors = ChipDefaults.chipColors(backgroundColor = SpotfurryColors.Emerald, contentColor = Color.Black)
                )
            }
        } else if (visible != null) {
            Box(
                modifier = Modifier.clip(RoundedCornerShape(12.dp)).background(Color.White).padding(7.dp),
                contentAlignment = Alignment.Center
            ) {
                QrCodeImage(visible.pairUrl, "Spotify 配对二维码", Modifier.size(qrSize))
            }
            Caption(
                text = warning ?: "配对码 ${visible.code}",
                emphasis = warning == null,
                color = if (warning != null) SpotfurryColors.Amber else SpotfurryColors.EmeraldSoft
            )
        } else {
            Caption(
                text = error ?: "正在创建二维码…",
                color = if (error != null) Color.White else SpotfurryColors.TextSecondary
            )
            if (checkBackend) {
                Caption(
                    text = health?.let { "GET · $it" } ?: "检测连接中…",
                    emphasis = true,
                    color = SpotfurryColors.InfoBlue
                )
            } else if (offerShort) {
                Chip(
                    label = "尝试短期登录",
                    onClick = { if (id == attempt && !completed) confirmShort = true },
                    modifier = Modifier.fillMaxWidth(),
                    colors = pillChipColors()
                )
            }
        }
        if (!exchanging && !confirmShort) Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            SmallIconBubble(
                icon = Icons.AutoMirrored.Filled.ArrowBack,
                onClick = { completed = true; onBack() },
                contentDescription = "返回",
                size = 36.dp,
                iconSize = 17.dp
            )
            if (!exchanging && (error != null || pending != null)) {
                SmallIconBubble(
                    icon = Icons.Filled.Refresh,
                    onClick = {
                        if (!completed && id == attempt && !exchanging) {
                            shortAttempt = -1
                            attempt++
                        }
                    },
                    contentDescription = "刷新二维码",
                    size = 36.dp,
                    iconSize = 17.dp
                )
            }
        }
    }
}

@Composable
private fun Caption(
    text: String,
    emphasis: Boolean = false,
    color: Color = if (emphasis) SpotfurryColors.EmeraldSoft else SpotfurryColors.TextSecondary
) {
    Text(
        text = text,
        color = color,
        fontSize = if (emphasis) 13.5.sp else 11.5.sp,
        lineHeight = if (emphasis) 17.sp else 15.sp,
        fontWeight = if (emphasis) FontWeight.Bold else FontWeight.Normal,
        textAlign = TextAlign.Center
    )
}

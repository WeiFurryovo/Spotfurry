package com.weifurry.spotfurry.presentation.routes

import androidx.compose.foundation.background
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
import androidx.compose.ui.graphics.Brush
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
import androidx.wear.compose.material3.Text
import com.weifurry.spotfurry.data.spotify.SpotifyPairingClient
import com.weifurry.spotfurry.data.spotify.SpotifyPairingConfig
import com.weifurry.spotfurry.data.spotify.SpotifyPairingStartResponse
import com.weifurry.spotfurry.data.spotify.SpotifySession
import com.weifurry.spotfurry.data.spotify.SpotifyPkce
import com.weifurry.spotfurry.data.spotify.loginHint
import com.weifurry.spotfurry.data.spotify.offerShortLogin
import com.weifurry.spotfurry.data.spotify.acceptPairing
import com.weifurry.spotfurry.data.spotify.canRetryStatus
import com.weifurry.spotfurry.data.spotify.isValidPairingBackend
import com.weifurry.spotfurry.data.spotify.needsHealthCheck
import com.weifurry.spotfurry.data.spotify.pairingHint
import com.weifurry.spotfurry.data.spotify.validationHint
import com.weifurry.spotfurry.presentation.components.QrCodeImage
import com.weifurry.spotfurry.presentation.components.SmallIconBubble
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

    BoxWithConstraints(
        modifier = Modifier.fillMaxSize().clip(CircleShape).background(
            Brush.radialGradient(listOf(Color(0xFF123F28), Color(0xFF07120D), Color.Black))
        ),
        contentAlignment = Alignment.Center
    ) {
        if (signedIn && !reauthorize) {
            Column(
                modifier = Modifier.fillMaxWidth(0.73f).verticalScroll(rememberScrollState())
                    .padding(vertical = 22.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Caption("Spotify 遥控", emphasis = true)
                Caption(if (account.canRefresh()) "自动续期已启用" else "短期登录 · 不可续期")
                val scopes = account.grantedScopes()
                Caption(when {
                    scopes == null -> "旧登录 · 权限待验证"
                    "playlist-read-private" !in scopes || "user-library-read" !in scopes -> "音乐库权限不完整"
                    else -> "歌单和收藏已授权"
                })
                AccountButton("进入遥控") {
                    signedIn = account.hasSession()
                    if (signedIn) onUseRemote()
                }
                AccountButton("重新授权") { reauthorize = true }
                AccountButton("清除手表登录", onDisconnect)
                AccountButton("返回", onBack)
            }
        } else {
            val size = minOf(maxWidth, maxHeight)
            SpotifyPairingRoute(config, account, onUseRemote, {
                if (reauthorize && signedIn) reauthorize = false else onBack()
            }, size.value.toInt())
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

    // The failed POST stays failed. Only the read-only check can resume with the screen.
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

    // Creating a session is not idempotent. Once the screen is visible, keep
    // this one request alive across a short STOP/START, but not a refresh or exit.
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
    // Code delivery is one-shot. Hand off to the exchange before scheduling any more polls.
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
        // Independent deadline: even a stalled GET cannot keep an expired QR on screen.
        LaunchedEffect(id, pending) {
            while (isPending()) {
                val remaining = pending.expiresAt - System.currentTimeMillis()
                if (remaining <= 0) {
                    error = "EXPIRED · 二维码已过期\n请核对时间后刷新"
                    session = null
                    break
                }
                delay(remaining.coerceAtMost(30_000L))
            }
        }
        LaunchedEffect(config, lifecycle, id, pending, waitingLegacy) {
            if (waitingLegacy) return@LaunchedEffect
            // Pause new polls, not the in-flight response. The server only hands
            // out a code once, so losing it on a brief screen-off breaks login.
            var failures = 0
            while (isPending()) {
                lifecycle.currentStateFlow.first { it.isAtLeast(Lifecycle.State.RESUMED) }
                if (!isPending()) break
                val remaining = pending.expiresAt - System.currentTimeMillis()
                if (remaining <= 0) {
                    error = "P2 · 等待超时，请核对表上时间"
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
                    error = "查询失败 · P1\n${failure.pairingHint()}"
                    checkBackend = failure.needsHealthCheck()
                    session = null
                    break
                }
                warning = null
                failures = 0
                val status = result.getOrThrow()
                val deadline = minOf(pending.expiresAt, status.expiresAt ?: pending.expiresAt)
                when {
                    status.status == "expired" -> error = "P2 · 配对已失效或已领取"
                    deadline <= System.currentTimeMillis() -> error = "P2 · 等待超时，请核对表上时间"
                    status.status == "failed" && status.error == "L502" ->
                        error = "L502 · 短期登录失败，请刷新"
                    !status.error.isNullOrBlank() -> error = "P2 · 配对失败，请刷新"
                    status.status == "pending" -> {
                        if (deadline < pending.expiresAt) session = pending.copy(expiresAt = deadline)
                        continue
                    }
                    status.status == "authorized" -> {
                        exchanging = true
                        handedOff = status
                        break
                    }
                    else -> error = "P2 · 配对状态异常，请刷新"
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
        verticalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        Caption(when {
            confirmShort -> "短期登录"
            error != null -> "配对诊断 V3"
            exchanging -> "完成授权"
            visible?.pkce == false -> "短期登录"
            else -> "手机扫码"
        }, emphasis = true)
        if (confirmShort) {
            Caption("将由配对服务换取临时令牌，不能自动续期。仅在信任该服务时使用。")
            AccountButton("确认并生成新码") {
                if (id == attempt && !completed && confirmShort && offerShort) {
                    shortAttempt = id + 1
                    attempt++
                }
            }
            AccountButton("取消") { confirmShort = false }
        } else if (exchanging) {
            Caption(if (session?.pkce == true) "手表正在连接 Spotify…" else "正在保存登录…")
        } else if (waitingLegacy) {
            Caption("旧版配对服务，仅支持短期登录，可能无法读取歌单。")
            if (!account.canStartShortLogin()) {
                Caption("已保护原有登录，请使用自动续期登录。")
            } else {
                AccountButton("使用短期登录") { legacyConfirmed = true }
            }
        } else if (visible != null) {
            Box(Modifier.clip(RoundedCornerShape(10.dp)).background(Color.White).padding(6.dp)) {
                QrCodeImage(visible.pairUrl, "Spotify 配对二维码", Modifier.size(qrSize))
            }
            Caption(warning ?: "配对码 ${visible.code}")
        } else {
            Caption(error ?: "正在创建二维码…")
            if (checkBackend) {
                Caption(health?.let { "GET · $it" } ?: "检测连接中…", emphasis = true)
            } else if (offerShort) {
                AccountButton("尝试短期登录") {
                    if (id == attempt && !completed) confirmShort = true
                }
            } else if (error != null) {
                Caption("点右侧按钮刷新")
            }
        }
        if (!exchanging && !confirmShort) Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            SmallIconBubble(
                icon = Icons.AutoMirrored.Filled.ArrowBack,
                onClick = { completed = true; onBack() },
                contentDescription = "返回音乐库",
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
                    contentDescription = "刷新 Spotify 二维码",
                    size = 36.dp,
                    iconSize = 17.dp
                )
            }
        }
    }
}

@Composable
private fun Caption(text: String, emphasis: Boolean = false) {
    Text(
        text = text,
        color = if (emphasis) Color(0xFF94F2C8) else Color(0xFFECF6F1),
        fontSize = if (emphasis) 14.sp else 12.sp,
        lineHeight = if (emphasis) 17.sp else 15.sp,
        fontWeight = if (emphasis) FontWeight.Bold else FontWeight.Normal,
        textAlign = TextAlign.Center
    )
}

@Composable
private fun AccountButton(text: String, onClick: () -> Unit) {
    Box(
        modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(50)).background(Color(0xFF173B28))
            .clickable(onClick = onClick).padding(horizontal = 8.dp, vertical = 12.dp),
        contentAlignment = Alignment.Center
    ) { Caption(text) }
}

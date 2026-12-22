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
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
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
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import androidx.wear.compose.material3.Text
import com.weifurry.spotfurry.data.applemusic.AppleMusicConfig
import com.weifurry.spotfurry.data.applemusic.AppleMusicPairingClient
import com.weifurry.spotfurry.data.applemusic.AppleMusicTokenStore
import com.weifurry.spotfurry.data.applemusic.ApplePairingState
import com.weifurry.spotfurry.data.applemusic.initialState
import com.weifurry.spotfurry.data.applemusic.isApplePairingBackend
import com.weifurry.spotfurry.presentation.components.QrCodeImage
import com.weifurry.spotfurry.presentation.components.SmallIconBubble
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

@Composable
internal fun AppleMusicPairingRoute(
    onBack: () -> Unit
) {
    val context = LocalContext.current
    val backend = remember(context) { AppleMusicConfig.fromResources(context).authBaseUrl }
    val tokenStore = remember(context) { AppleMusicTokenStore(context) }
    val client = remember { AppleMusicPairingClient() }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val lifecycleState by lifecycle.currentStateFlow.collectAsState()
    var attempt by remember(backend) { mutableIntStateOf(0) }
    var leaving by remember { mutableStateOf(false) }
    if (leaving) return

    val id = attempt
    fun isCurrent() = !leaving && attempt == id
    var state by remember(backend, id) {
        mutableStateOf<ApplePairingState>(
            if (isApplePairingBackend(backend)) ApplePairingState.Creating else ApplePairingState.Unconfigured
        )
    }

    // One POST per attempt, even if the watch is backgrounded while the request is in flight.
    // Only the read-only poll below is restarted on resume.
    LaunchedEffect(backend, id) {
        if (state != ApplePairingState.Creating) return@LaunchedEffect
        lifecycle.currentStateFlow.first { it.isAtLeast(Lifecycle.State.RESUMED) }
        if (!isCurrent()) return@LaunchedEffect
        val result = client.startPairing(backend)
        currentCoroutineContext().ensureActive()
        if (isCurrent()) state = result.getOrNull().initialState(System.currentTimeMillis())
    }

    val pending = state as? ApplePairingState.Pending
    if (pending != null) {
        val session = pending.session
        fun isPending() = isCurrent() && state === pending
        LaunchedEffect(lifecycle, id, pending) {
            lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
                if (!isPending()) return@repeatOnLifecycle
                val remaining = session.expiresAt - System.currentTimeMillis()
                if (remaining <= 0) {
                    state = ApplePairingState.Expired
                    return@repeatOnLifecycle
                }
                // Hide the code at its deadline even if a blocking HTTP read is still in progress.
                launch {
                    delay(remaining)
                    if (isPending()) state = ApplePairingState.Expired
                }
                while (isPending()) {
                    delay(session.pollAfterMs.coerceAtLeast(MIN_POLL_INTERVAL_MS).toLong())
                    if (!isPending()) break
                    if (System.currentTimeMillis() >= session.expiresAt) {
                        state = ApplePairingState.Expired
                        break
                    }
                    val result = client.checkStatus(backend, session.sessionId, session.watchSecret)
                    currentCoroutineContext().ensureActive()
                    if (!isPending()) break
                    state = pending.afterPoll(result.getOrNull(), System.currentTimeMillis()) { token ->
                        tokenStore.musicUserToken = token
                    }
                }
            }
        }
    }

    // Don't draw a stale code for a frame when waking up or navigating away.
    val visibleState = when {
        pending == null -> state
        !lifecycleState.isAtLeast(Lifecycle.State.RESUMED) -> return
        pending.session.expiresAt <= System.currentTimeMillis() -> ApplePairingState.Expired
        else -> pending
    }
    key(id, visibleState is ApplePairingState.Pending) {
        ApplePairingContent(
            state = visibleState,
            onBack = {
                if (isCurrent()) {
                    leaving = true
                    onBack()
                }
            },
            onRefresh = { if (isCurrent()) attempt++ }
        )
    }
}

@Composable
private fun ApplePairingContent(
    state: ApplePairingState,
    onBack: () -> Unit,
    onRefresh: () -> Unit
) {
    BoxWithConstraints(
        modifier = Modifier.fillMaxSize().clip(CircleShape).background(
            Brush.radialGradient(listOf(Color(0xFF111111), Color(0xFF050505), Color.Black))
        ),
        contentAlignment = Alignment.Center
    ) {
        // Keep the whole white square inside the round display. Text and controls scroll below it.
        val qrFrame = minOf(minOf(maxWidth, maxHeight) * 0.64f, 156.dp)
        val topPadding = if (state is ApplePairingState.Pending) (maxHeight - qrFrame) / 2 else 22.dp
        Column(
            modifier = Modifier.fillMaxWidth(0.78f).verticalScroll(rememberScrollState())
                .padding(top = topPadding, bottom = 22.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(5.dp)
        ) {
            if (state is ApplePairingState.Pending) {
                Box(Modifier.size(qrFrame).clip(RoundedCornerShape(10.dp)).background(Color.White).padding(6.dp)) {
                    QrCodeImage(state.session.pairUrl, "Apple Music 配对二维码", Modifier.fillMaxSize())
                }
                PairingCaption("配对码 ${state.session.code}", emphasis = true)
            } else {
                PairingCaption("Apple Music 登录", emphasis = true)
            }
            PairingCaption(
                when (state) {
                    ApplePairingState.Unconfigured -> "请配置 HTTPS 配对服务"
                    ApplePairingState.Creating -> "正在创建二维码…"
                    ApplePairingState.Failed -> "配对失败，请检查网络后刷新"
                    ApplePairingState.Invalid -> "配对信息无效，请刷新"
                    ApplePairingState.Expired -> "二维码已过期，请刷新"
                    ApplePairingState.Authorized -> "已登录，授权已保存到手表"
                    is ApplePairingState.Pending -> "用手机扫码登录 Apple Music"
                }
            )
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                SmallIconBubble(
                    icon = Icons.AutoMirrored.Filled.ArrowBack,
                    onClick = onBack,
                    contentDescription = "返回 Apple Music"
                )
                if (state != ApplePairingState.Authorized && state != ApplePairingState.Creating &&
                    state != ApplePairingState.Unconfigured
                ) {
                    SmallIconBubble(
                        icon = Icons.Filled.Refresh,
                        onClick = onRefresh,
                        contentDescription = "刷新 Apple Music 二维码"
                    )
                }
            }
        }
    }
}

@Composable
private fun PairingCaption(text: String, emphasis: Boolean = false) {
    Text(
        text = text,
        color = if (emphasis) Color(0xFFF5F5F5) else Color(0xFFBCBCBC),
        fontSize = if (emphasis) 13.sp else 12.sp,
        lineHeight = if (emphasis) 16.sp else 15.sp,
        fontWeight = if (emphasis) FontWeight.Bold else FontWeight.Normal,
        textAlign = TextAlign.Center
    )
}

private const val MIN_POLL_INTERVAL_MS = 1_000

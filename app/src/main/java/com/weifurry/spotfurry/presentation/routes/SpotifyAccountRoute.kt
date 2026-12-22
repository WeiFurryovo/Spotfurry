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
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import androidx.wear.compose.material3.Text
import com.weifurry.spotfurry.data.spotify.SpotifyPairingClient
import com.weifurry.spotfurry.data.spotify.SpotifyPairingConfig
import com.weifurry.spotfurry.data.spotify.SpotifyPairingStartResponse
import com.weifurry.spotfurry.data.spotify.SpotifyTokenStore
import com.weifurry.spotfurry.data.spotify.canRetryStatus
import com.weifurry.spotfurry.data.spotify.needsHealthCheck
import com.weifurry.spotfurry.data.spotify.pairingHint
import com.weifurry.spotfurry.data.spotify.validationHint
import com.weifurry.spotfurry.presentation.components.QrCodeImage
import com.weifurry.spotfurry.presentation.components.SmallIconBubble
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive

@Composable
internal fun SpotifyAccountRoute(
    tokenStore: SpotifyTokenStore,
    onUseRemote: () -> Unit,
    onDisconnect: () -> Unit,
    onBack: () -> Unit
) {
    val context = LocalContext.current
    val config = remember(context) { SpotifyPairingConfig.fromResources(context) }
    var signedIn by remember(tokenStore) { mutableStateOf(tokenStore.validAccessToken().isNotBlank()) }

    BoxWithConstraints(
        modifier = Modifier.fillMaxSize().clip(CircleShape).background(
            Brush.radialGradient(listOf(Color(0xFF123F28), Color(0xFF07120D), Color.Black))
        ),
        contentAlignment = Alignment.Center
    ) {
        if (signedIn) {
            Column(
                modifier = Modifier.fillMaxWidth(0.73f).verticalScroll(rememberScrollState())
                    .padding(vertical = 22.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Caption("Spotify 遥控", emphasis = true)
                Caption("控制已有播放设备\n音频不在本应用播放")
                AccountButton("进入遥控") {
                    signedIn = tokenStore.validAccessToken().isNotBlank()
                    if (signedIn) onUseRemote()
                }
                AccountButton("清除手表登录", onDisconnect)
                AccountButton("返回", onBack)
            }
        } else {
            val size = minOf(maxWidth, maxHeight)
            SpotifyPairingRoute(config, tokenStore, onUseRemote, onBack, size.value.toInt())
        }
    }
}

@Composable
private fun SpotifyPairingRoute(
    config: SpotifyPairingConfig,
    tokenStore: SpotifyTokenStore,
    onAuthorized: () -> Unit,
    onBack: () -> Unit,
    diameter: Int
) {
    val client = remember { SpotifyPairingClient() }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var attempt by remember { mutableIntStateOf(0) }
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

    // Keep a pending QR across a short trip to the watch face. Never accept a stale response.
    LaunchedEffect(config, lifecycle, attempt) {
        val activeAttempt = attempt
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            if (completed || error != null) return@repeatOnLifecycle
            if (!config.authBaseUrl.startsWith("https://", ignoreCase = true)) {
                error = "请配置 HTTPS 配对服务"
                return@repeatOnLifecycle
            }
            val current = session ?: run {
                val result = client.startPairing(config.authBaseUrl)
                currentCoroutineContext().ensureActive()
                if (activeAttempt != attempt || completed) return@repeatOnLifecycle
                val created = result.getOrElse {
                    error = "创建失败 · S1\n${it.pairingHint()}"
                    checkBackend = it.needsHealthCheck()
                    return@repeatOnLifecycle
                }
                created.validationHint()?.let {
                    error = "会话无效 · S2\n$it"
                    return@repeatOnLifecycle
                }
                session = created
                created
            }
            var failures = 0
            while (activeAttempt == attempt && error == null && !completed) {
                val remainingMs = current.expiresAt - System.currentTimeMillis()
                if (remainingMs <= 0) {
                    error = "EXPIRED · 二维码已过期\n请核对时间后刷新"
                    break
                }
                val interval = current.pollAfterMs.coerceAtLeast(1_000).toLong()
                delay(minOf(interval * (1 + failures), remainingMs))
                if (activeAttempt != attempt || completed) break
                if (System.currentTimeMillis() >= current.expiresAt) continue
                val result = client.checkStatus(config.authBaseUrl, current.sessionId, current.watchSecret)
                currentCoroutineContext().ensureActive()
                if (activeAttempt != attempt || completed) break
                val failure = result.exceptionOrNull()
                if (failure != null) {
                    if (failure.canRetryStatus() && failures < 2) {
                        failures++
                        warning = "网络波动 · 重试 $failures/2"
                        continue
                    }
                    error = "查询失败 · P1\n${failure.pairingHint()}"
                    checkBackend = failure.needsHealthCheck()
                    break
                }
                warning = null
                failures = 0
                val status = result.getOrThrow()
                when (status.status) {
                    "pending" -> continue
                    "authorized" -> {
                        val token = status.accessToken.orEmpty()
                        val seconds = status.expiresIn ?: 3_600
                        if (token.isBlank() || seconds <= 60) {
                            error = "登录结果无效，请刷新"
                        } else {
                            tokenStore.saveAccessToken(token, seconds)
                            completed = true
                            onAuthorized()
                        }
                    }
                    "expired" -> error = "二维码已过期，请刷新"
                    else -> error = "P2 · 配对状态异常，请刷新"
                }
            }
        }
    }

    val qrSize = (diameter - 110).coerceIn(76, 122).dp
    val visible = session?.takeIf { error == null && !completed }
    Column(
        modifier = Modifier.fillMaxWidth(0.82f).verticalScroll(rememberScrollState()).padding(vertical = 14.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        Caption(if (error == null) "手机扫码" else "配对诊断 V2", emphasis = true)
        if (visible != null) {
            Box(Modifier.clip(RoundedCornerShape(10.dp)).background(Color.White).padding(6.dp)) {
                QrCodeImage(visible.pairUrl, "Spotify 配对二维码", Modifier.size(qrSize))
            }
            Caption(warning ?: "配对码 ${visible.code}")
        } else {
            Caption(error ?: if (completed) "已登录" else "正在创建二维码…")
            if (checkBackend) {
                Caption(health?.let { "GET · $it" } ?: "检测连接中…", emphasis = true)
            } else if (error != null) {
                Caption("点右侧按钮刷新")
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            SmallIconBubble(
                icon = Icons.AutoMirrored.Filled.ArrowBack,
                onClick = { completed = true; onBack() },
                contentDescription = "返回音乐库",
                size = 36.dp,
                iconSize = 17.dp
            )
            SmallIconBubble(
                icon = Icons.Filled.Refresh,
                onClick = { attempt++ },
                contentDescription = "刷新 Spotify 二维码",
                size = 36.dp,
                iconSize = 17.dp
            )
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

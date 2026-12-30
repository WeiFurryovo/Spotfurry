@file:OptIn(com.google.android.horologist.annotations.ExperimentalHorologistApi::class)

package com.weifurry.spotfurry.presentation.routes

import android.os.Build
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.toggleableState
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.wear.compose.material.ChipDefaults
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.material3.ScreenScaffold
import androidx.wear.compose.material3.Text
import com.google.android.horologist.compose.layout.ScalingLazyColumn
import com.google.android.horologist.compose.layout.rememberResponsiveColumnState
import com.google.android.horologist.compose.material.Chip
import com.google.android.horologist.compose.material.Icon
import com.google.android.horologist.compose.material.ResponsiveListHeader
import com.google.android.horologist.images.base.paintable.ImageVectorPaintable.Companion.asPaintable
import com.weifurry.spotfurry.audio.AheadStatus
import com.weifurry.spotfurry.audio.continuationProbe
import com.weifurry.spotfurry.connect.ReceiverSettings
import com.weifurry.spotfurry.connect.ReceiverStatus
import com.weifurry.spotfurry.data.spotify.SpotifyLibraryClient
import com.weifurry.spotfurry.data.spotify.SpotifyLibraryQuery
import com.weifurry.spotfurry.data.spotify.SpotifyLibrarySource
import com.weifurry.spotfurry.data.spotify.SpotifySession
import com.weifurry.spotfurry.playback.playbackAccess
import com.weifurry.spotfurry.playplay.PlayPlayStateBus
import com.weifurry.spotfurry.presentation.theme.SpotfurryColors

@Composable
internal fun browseColors(active: Boolean = false) = ChipDefaults.chipColors(
    backgroundColor = Color.Transparent,
    contentColor = if (active) SpotfurryColors.Emerald else Color.White,
    secondaryContentColor = SpotfurryColors.TextSecondary,
    iconColor = if (active) SpotfurryColors.Emerald else Color.White
)

@Composable
internal fun rememberBrowseColumn() = rememberResponsiveColumnState(
    contentPadding = { PaddingValues(start = 4.dp, end = 4.dp, top = 10.dp, bottom = 48.dp) },
    verticalArrangement = Arrangement.spacedBy(4.dp)
)

@Composable
internal fun BrowseHeading(title: String) {
    ResponsiveListHeader(contentPadding = PaddingValues(vertical = 6.dp)) {
        Text(
            text = title, modifier = Modifier.fillMaxWidth(), textAlign = TextAlign.Center,
            style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold, color = Color.White
        )
    }
}

@Composable
internal fun BrowseSettingsButton(onSettings: () -> Unit) {
    Chip(
        label = {
            Text(
                text = "设置", modifier = Modifier.fillMaxWidth(), textAlign = TextAlign.Center,
                style = MaterialTheme.typography.titleMedium, color = Color.White
            )
        },
        onClick = onSettings, modifier = Modifier.fillMaxWidth(.62f).height(48.dp),
        shape = CircleShape, border = ChipDefaults.outlinedChipBorder(Color.White), colors = browseColors()
    )
}

@Composable
internal fun LibraryRoute(
    session: SpotifySession,
    client: SpotifyLibraryClient,
    visible: Boolean,
    onAccount: () -> Unit,
    onSearch: (SearchSource) -> Unit,
    onOpenNowPlaying: () -> Unit,
    onOpen: (SpotifyLibraryQuery) -> Unit,
    onOpenLocalFile: () -> Unit,
    onOpenOnlineAudio: () -> Unit,
    onSettings: () -> Unit
) {
    val column = rememberBrowseColumn()
    val colors = browseColors()
    val albums = rememberAlbumPreview(session, client, visible)
    ScreenScaffold(scrollState = column.state, timeText = {}) {
        ScalingLazyColumn(column) {
            item { Icon(Icons.Filled.LibraryMusic.asPaintable(), null, Modifier.size(20.dp), tint = Color.White) }
            item { BrowseHeading("音乐库") }
            item { Chip("歌单", { onOpen(SpotifyLibraryQuery()) }, icon = Icons.Filled.MusicNote.asPaintable(), colors = colors) }
            item { LikedSongsChip { onOpen(SpotifyLibraryQuery(SpotifyLibrarySource.LikedSongs)) } }
            albumPreviewRows(albums, column.state, visible, onAccount, onSearch, onOpen)
            item { Chip("本地文件", onOpenLocalFile, icon = Icons.Filled.FolderOpen.asPaintable(), colors = colors) }
            item { Chip("在线音频", onOpenOnlineAudio, icon = Icons.Filled.Public.asPaintable(), colors = colors) }
            item { Chip("正在播放", onOpenNowPlaying, icon = Icons.Filled.GraphicEq.asPaintable(), colors = colors) }
            item { BrowseSettingsButton(onSettings) }
        }
    }
}

@Composable
internal fun SettingsRoute(
    session: SpotifySession,
    library: SpotifyLibraryClient,
    onOpenSpotifyAccount: () -> Unit,
    onOpenPlayPlaySettings: () -> Unit,
    onOpenLocalFile: () -> Unit,
    onOpenLabTools: () -> Unit
) {
    val context = LocalContext.current.applicationContext
    val receiver = ReceiverSettings.enabled(context)
    val receiverEnabled by receiver.collectAsStateWithLifecycle()
    val receiverReport by ReceiverSettings.status.collectAsStateWithLifecycle()
    val receiverStatus = receiverReport.status
    val playPlay by PlayPlayStateBus.flow.collectAsStateWithLifecycle()
    val account by session.accountChanges.collectAsStateWithLifecycle()
    val diagnostics = rememberLibraryDiagnostics(session, library, account, playPlay)
    val timing by continuationProbe.latest.collectAsStateWithLifecycle()
    val column = rememberBrowseColumn()
    val colors = browseColors()
    ScreenScaffold(scrollState = column.state, timeText = {}) {
        ScalingLazyColumn(column) {
            item { Icon(Icons.Filled.Settings.asPaintable(), null, Modifier.size(20.dp), tint = Color.White) }
            item { BrowseHeading("设置") }
            item(key = "account-$account") {
                Chip(
                    label = if (session.hasSession()) "Spotify 账号" else "登录 Spotify",
                    secondaryLabel = session.playbackAccess().label,
                    onClick = onOpenSpotifyAccount, icon = Icons.Filled.AccountCircle.asPaintable(), colors = colors
                )
            }
            item { Chip("本地文件", onOpenLocalFile, icon = Icons.Filled.FolderOpen.asPaintable(), colors = colors) }
            item {
                Chip(
                    label = "PlayPlay v5 本机播放", onClick = onOpenPlayPlaySettings,
                    icon = Icons.Filled.MusicNote.asPaintable(), colors = colors,
                    secondaryLabel = when {
                        !playPlay.enabled -> "已关闭 · 需确认风险开启"
                        playPlay.authorized -> "已开启 · Desktop 已授权"
                        else -> "已开启 · 待扫码授权"
                    }
                )
            }
            item(key = "receiver-toggle") {
                val toggle = if (receiverEnabled) Icons.Filled.ToggleOn else Icons.Filled.ToggleOff
                Chip(
                    label = "允许手机遥控",
                    secondaryLabel = if (!receiverEnabled) "已关闭" else when (receiverStatus) {
                        ReceiverStatus.IDLE -> "已开启 · 未连接"
                        ReceiverStatus.CONNECTING -> "连接中"
                        ReceiverStatus.ONLINE -> "已连接"
                        ReceiverStatus.OTHER_ACTIVE -> "其他设备正在播放"
                        ReceiverStatus.UNCONFIRMED -> receiverReport.issue?.label ?: "连接未确认"
                        ReceiverStatus.FAILED -> receiverReport.issue?.label ?: "连接失败"
                        ReceiverStatus.DENIED -> "连接被拒绝"
                        ReceiverStatus.RATE_LIMITED -> "请求受限，请稍后再试"
                    },
                    onClick = { ReceiverSettings.setEnabled(context, !receiver.value) },
                    modifier = Modifier.semantics {
                        role = Role.Switch
                        toggleableState = ToggleableState(receiverEnabled)
                    },
                    icon = toggle.asPaintable(), colors = browseColors(active = receiverEnabled)
                )
            }
            if (receiverEnabled) receiverReport.code?.let { code ->
                item(key = "receiver-diagnostic") {
                    Text(
                        "遥控诊断：$code", modifier = Modifier.fillMaxWidth(.9f), textAlign = TextAlign.Center,
                        style = MaterialTheme.typography.bodySmall, color = SpotfurryColors.TextSecondary
                    )
                }
            }
            if (receiverEnabled && receiverStatus == ReceiverStatus.ONLINE) {
                item(key = "receiver-name") {
                    val name = Build.MODEL.orEmpty().trim().ifBlank { "Spotfurry" }
                    Text(
                        "设备名：$name", modifier = Modifier.fillMaxWidth(.86f), textAlign = TextAlign.Center,
                        style = MaterialTheme.typography.bodySmall, color = Color.White
                    )
                }
            }
            item(key = "receiver-disclosure") {
                Text(
                    "实验功能：同账号设备\n可看到手表并控制播放，\n包括恢复播放。",
                    modifier = Modifier.fillMaxWidth(.86f), textAlign = TextAlign.Center,
                    style = MaterialTheme.typography.bodySmall, color = SpotfurryColors.TextSecondary
                )
            }
            libraryDiagnosticRows(diagnostics)
            timing?.let { sample ->
                item(key = "continuation-timing") {
                    val target = if (sample.outputMs != null) "输出回调" else "播放就绪"
                    val ahead = when (sample.ahead) {
                        AheadStatus.COLD -> "未提前准备"
                        AheadStatus.READY -> "已复用预备项"
                        AheadStatus.LATE -> "预备未完成，常规启动"
                        AheadStatus.FAILED -> "预备失败，常规启动"
                    }
                    Text(
                        "上次续播至$target\n${sample.totalMs} ms\n$ahead",
                        modifier = Modifier.fillMaxWidth(.86f), textAlign = TextAlign.Center,
                        style = MaterialTheme.typography.bodySmall, color = SpotfurryColors.TextSecondary
                    )
                }
                item(key = "continuation-stages") {
                    val output = sample.outputMs?.let { "输出回调 +$it ms" } ?: "暂无输出回调"
                    Text(
                        "调度 ${sample.dispatchMs} ms\n准备 ${sample.prepareMs} ms\n$output",
                        modifier = Modifier.fillMaxWidth(.86f), textAlign = TextAlign.Center,
                        style = MaterialTheme.typography.bodySmall, color = SpotfurryColors.TextSecondary
                    )
                }
            }
            item { Chip("开发者选项", onOpenLabTools, icon = Icons.Filled.Tune.asPaintable(), colors = colors) }
        }
    }
}

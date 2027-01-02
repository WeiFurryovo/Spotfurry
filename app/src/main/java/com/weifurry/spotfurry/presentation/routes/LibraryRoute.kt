@file:OptIn(com.google.android.horologist.annotations.ExperimentalHorologistApi::class)

package com.weifurry.spotfurry.presentation.routes

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.filled.*
import androidx.compose.material.icons.outlined.Info
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.toggleableState
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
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
import com.google.android.horologist.images.base.paintable.BitmapPaintable.Companion.asPaintable
import com.google.android.horologist.images.base.paintable.ImageVectorPaintable.Companion.asPaintable
import com.google.android.horologist.media.ui.material3.components.MediaArtwork
import com.weifurry.spotfurry.audio.AudioOutputPolicy
import com.weifurry.spotfurry.connect.ReceiverSettings
import com.weifurry.spotfurry.connect.ReceiverStatus
import com.weifurry.spotfurry.data.spotify.SpotifyLibraryQuery
import com.weifurry.spotfurry.data.spotify.SpotifyLibrarySource
import com.weifurry.spotfurry.data.spotify.SpotifySession
import com.weifurry.spotfurry.playplay.PlayPlayLibraryClient
import com.weifurry.spotfurry.playplay.PlayPlayPreferences
import com.weifurry.spotfurry.playplay.PlayPlayQuality
import com.weifurry.spotfurry.playplay.PlayPlayStateBus
import com.weifurry.spotfurry.playplay.libraryRevision
import com.weifurry.spotfurry.presentation.components.openBluetoothSettings
import com.weifurry.spotfurry.presentation.components.rememberSpotifyArtwork
import com.weifurry.spotfurry.presentation.theme.SpotfurryColors

@Composable
internal fun browseColors(active: Boolean = false) = ChipDefaults.chipColors(
    backgroundColor = Color.Transparent,
    contentColor = if (active) SpotfurryColors.Emerald else Color.White,
    secondaryContentColor = SpotfurryColors.TextSecondary,
    iconColor = if (active) SpotfurryColors.Emerald else Color.White
)

@Composable
internal fun pillChipColors(active: Boolean = false) = ChipDefaults.chipColors(
    backgroundColor = if (active) SpotfurryColors.EmeraldContainer else SpotfurryColors.PillDark,
    contentColor = if (active) SpotfurryColors.EmeraldSoft else Color.White,
    secondaryContentColor = SpotfurryColors.TextSecondary,
    iconColor = if (active) SpotfurryColors.Emerald else Color.White
)

@Composable
internal fun rememberBrowseColumn() = rememberResponsiveColumnState(
    contentPadding = { PaddingValues(start = 6.dp, end = 6.dp, top = 10.dp, bottom = 78.dp) },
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
internal fun OutlinedPillButton(
    label: String,
    onClick: () -> Unit,
    color: Color = Color.White,
    borderColor: Color = SpotfurryColors.OutlinedPillBorder
) {
    Chip(
        label = {
            Text(
                text = label, modifier = Modifier.fillMaxWidth(), textAlign = TextAlign.Center,
                style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold, color = color
            )
        },
        onClick = onClick, modifier = Modifier.fillMaxWidth(.58f).height(46.dp),
        shape = CircleShape, border = ChipDefaults.outlinedChipBorder(borderColor), colors = browseColors()
    )
}

@Composable
internal fun BrowseSettingsButton(onSettings: () -> Unit) {
    OutlinedPillButton("设置", onSettings)
}

@Composable
internal fun LibraryRoute(
    onOpen: (SpotifyLibraryQuery) -> Unit
) {
    val column = rememberBrowseColumn()
    val colors = browseColors()
    ScreenScaffold(scrollState = column.state, timeText = {}) {
        ScalingLazyColumn(column, Modifier.background(SpotfurryColors.OledBlack)) {
            item(key = "icon") { Icon(Icons.Filled.LibraryMusic.asPaintable(), null, Modifier.size(20.dp), tint = Color.White) }
            item(key = "heading") { BrowseHeading("音乐库") }
            item(key = "liked") {
                Chip(
                    "已点赞的歌曲",
                    { onOpen(SpotifyLibraryQuery(SpotifyLibrarySource.LikedSongs)) },
                    icon = Icons.Filled.Favorite.asPaintable(),
                    colors = colors
                )
            }
            item(key = "playlists") {
                Chip(
                    "歌单",
                    { onOpen(SpotifyLibraryQuery(SpotifyLibrarySource.Playlists)) },
                    icon = Icons.Filled.MusicNote.asPaintable(),
                    colors = colors
                )
            }
            item(key = "albums") {
                Chip(
                    "专辑",
                    { onOpen(SpotifyLibraryQuery(SpotifyLibrarySource.SavedAlbums)) },
                    icon = Icons.Filled.Album.asPaintable(),
                    colors = colors
                )
            }
        }
    }
}

@Composable
internal fun SettingsRoute(
    session: SpotifySession,
    playPlayLibrary: PlayPlayLibraryClient,
    onOpenSpotifyAccount: () -> Unit,
    onOpenPlayPlaySettings: () -> Unit,
    onOpenAudioQuality: () -> Unit,
    onOpenLabTools: () -> Unit
) {
    val context = LocalContext.current.applicationContext
    val receiver = ReceiverSettings.enabled(context)
    val receiverEnabled by receiver.collectAsStateWithLifecycle()
    val receiverReport by ReceiverSettings.status.collectAsStateWithLifecycle()
    val receiverStatus = receiverReport.status
    val playPlay by PlayPlayStateBus.flow.collectAsStateWithLifecycle()
    val profile by playPlayLibrary.profile.collectAsStateWithLifecycle()
    val quality by PlayPlayPreferences.qualityFlow.collectAsStateWithLifecycle()
    val normEnabled by PlayPlayPreferences.normalizationFlow.collectAsStateWithLifecycle()
    val account by session.accountChanges.collectAsStateWithLifecycle()
    var headphonesOnly by remember(context) { mutableStateOf(AudioOutputPolicy.isHeadphonesOnly(context)) }
    LaunchedEffect(context) { PlayPlayPreferences.sync(context) }
    val localRevision = playPlay.libraryRevision
    LaunchedEffect(localRevision) {
        if (localRevision != null && playPlayLibrary.profile.value == null) {
            playPlayLibrary.loadProfile(localRevision)
        }
    }

    val column = rememberBrowseColumn()
    val colors = browseColors()
    ScreenScaffold(scrollState = column.state, timeText = {}) {
        ScalingLazyColumn(column, Modifier.background(SpotfurryColors.OledBlack)) {
            item(key = "heading") {
                val activeProfile = profile
                if (activeProfile != null) {
                    val avatarBitmap = rememberSpotifyArtwork(activeProfile.avatarUrl)
                    Column(
                        modifier = Modifier.fillMaxWidth().padding(top = 4.dp, bottom = 6.dp),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        val circle = Modifier.size(46.dp).clip(CircleShape)
                        if (avatarBitmap != null) {
                            key(avatarBitmap) { MediaArtwork(avatarBitmap.asPaintable(), activeProfile.displayName, circle) }
                        } else {
                            Icon(
                                Icons.Filled.AccountCircle.asPaintable(), null,
                                circle.background(SpotfurryColors.PillDark).padding(6.dp),
                                tint = SpotfurryColors.TextSecondary
                            )
                        }
                        Spacer(Modifier.height(6.dp))
                        Text(
                            text = activeProfile.displayName,
                            color = Color.White,
                            fontSize = 15.5.sp,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            textAlign = TextAlign.Center,
                            modifier = Modifier.fillMaxWidth(.84f)
                        )
                    }
                } else {
                    BrowseHeading("设置")
                }
            }
            item(key = "playplay") {
                Chip(
                    label = "本机播放",
                    secondaryLabel = when {
                        !playPlay.enabled -> "未开启"
                        playPlay.authorized -> "PlayPlay · 已授权"
                        else -> "PlayPlay · 待扫码授权"
                    },
                    onClick = onOpenPlayPlaySettings,
                    icon = Icons.Filled.Watch.asPaintable(),
                    colors = browseColors(active = playPlay.enabled && playPlay.authorized)
                )
            }
            item(key = "audio-quality") {
                Chip(
                    label = "音频质量",
                    secondaryLabel = "${quality.label} · ${if (normEnabled) "音量均衡开" else "原始响度"}",
                    onClick = onOpenAudioQuality,
                    icon = Icons.Filled.Equalizer.asPaintable(),
                    colors = colors
                )
            }
            item(key = "receiver-toggle") {
                Chip(
                    label = "允许手机遥控",
                    secondaryLabel = if (!receiverEnabled) "已关闭" else when (receiverStatus) {
                        ReceiverStatus.IDLE -> "已开启"
                        ReceiverStatus.CONNECTING -> "连接中"
                        ReceiverStatus.ONLINE -> "已连接"
                        ReceiverStatus.OTHER_ACTIVE -> "其他设备播放中"
                        ReceiverStatus.UNCONFIRMED -> "等待确认"
                        ReceiverStatus.FAILED -> "连接失败"
                        ReceiverStatus.DENIED -> "连接被拒绝"
                        ReceiverStatus.RATE_LIMITED -> "请求受限"
                    },
                    onClick = { ReceiverSettings.setEnabled(context, !receiver.value) },
                    modifier = Modifier.semantics {
                        role = Role.Switch
                        toggleableState = ToggleableState(receiverEnabled)
                    },
                    icon = Icons.Filled.Devices.asPaintable(),
                    colors = browseColors(active = receiverEnabled)
                )
            }
            item(key = "headphones-only") {
                Chip(
                    label = "仅蓝牙耳机",
                    secondaryLabel = if (headphonesOnly) "已开启 · 禁止外放" else "已关闭 · 允许外放",
                    onClick = {
                        val next = !headphonesOnly
                        AudioOutputPolicy.setHeadphonesOnly(context, next)
                        headphonesOnly = next
                    },
                    modifier = Modifier.semantics {
                        role = Role.Switch
                        toggleableState = ToggleableState(headphonesOnly)
                    },
                    icon = Icons.Filled.Headphones.asPaintable(),
                    colors = browseColors(active = headphonesOnly)
                )
            }
            item(key = "bluetooth") {
                Chip(
                    label = "连接蓝牙耳机",
                    onClick = { context.openBluetoothSettings() },
                    icon = Icons.Filled.Bluetooth.asPaintable(),
                    colors = colors
                )
            }
            item(key = "account-$account") {
                Chip(
                    label = if (session.hasSession()) "Spotify 账号" else "登录 Web 账号",
                    secondaryLabel = if (session.hasSession()) "Web API · 已登录" else "可选 · 备用遥控",
                    onClick = onOpenSpotifyAccount,
                    icon = Icons.Filled.AccountCircle.asPaintable(),
                    colors = colors
                )
            }
            item(key = "about") {
                Chip(
                    label = "关于与工具",
                    onClick = onOpenLabTools,
                    icon = Icons.Outlined.Info.asPaintable(),
                    colors = colors
                )
            }
        }
    }
}

@Composable
internal fun AudioQualityRoute() {
    val context = LocalContext.current.applicationContext
    val quality by PlayPlayPreferences.qualityFlow.collectAsStateWithLifecycle()
    val normEnabled by PlayPlayPreferences.normalizationFlow.collectAsStateWithLifecycle()
    LaunchedEffect(context) { PlayPlayPreferences.sync(context) }

    val column = rememberBrowseColumn()
    ScreenScaffold(scrollState = column.state, timeText = {}) {
        ScalingLazyColumn(column, Modifier.background(SpotfurryColors.OledBlack)) {
            item(key = "heading") { BrowseHeading("音频质量") }
            item(key = "note") {
                Text(
                    "使用更高音质可能会增加耗电和流量消耗。",
                    modifier = Modifier.fillMaxWidth(.88f).padding(bottom = 4.dp),
                    color = SpotfurryColors.TextSecondary,
                    fontSize = 12.sp,
                    lineHeight = 16.sp,
                    textAlign = TextAlign.Center
                )
            }
            PlayPlayQuality.entries.forEach { tier ->
                val selected = quality == tier
                val shortTitle = when (tier) {
                    PlayPlayQuality.LOW_96 -> "省流"
                    PlayPlayQuality.NORMAL_160 -> "标准"
                    PlayPlayQuality.HIGH_320 -> "高音质"
                }
                val shortSubtitle = when (tier) {
                    PlayPlayQuality.LOW_96 -> "96 kbps · 更省电"
                    PlayPlayQuality.NORMAL_160 -> "160 kbps · 默认"
                    PlayPlayQuality.HIGH_320 -> "320 kbps · 最高"
                }
                item(key = "tier-${tier.name}") {
                    Chip(
                        label = {
                            Text(
                                shortTitle,
                                modifier = Modifier.fillMaxWidth(),
                                textAlign = TextAlign.Center,
                                fontWeight = FontWeight.Bold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                color = if (selected) SpotfurryColors.EmeraldSoft else Color.White
                            )
                        },
                        secondaryLabel = {
                            Text(
                                shortSubtitle,
                                modifier = Modifier.fillMaxWidth(),
                                textAlign = TextAlign.Center,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                color = SpotfurryColors.TextSecondary
                            )
                        },
                        onClick = { PlayPlayPreferences.setQuality(context, tier) },
                        modifier = Modifier.fillMaxWidth(.94f).height(54.dp),
                        shape = CircleShape,
                        border = if (selected) ChipDefaults.outlinedChipBorder(SpotfurryColors.EmeraldBorder) else ChipDefaults.chipBorder(),
                        colors = pillChipColors(active = selected)
                    )
                }
            }
            item(key = "normalization") {
                Chip(
                    label = "音量均衡",
                    secondaryLabel = if (normEnabled) "已开启 · ReplayGain" else "已关闭 · 原始响度",
                    icon = Icons.AutoMirrored.Filled.VolumeUp.asPaintable(),
                    onClick = { PlayPlayPreferences.setNormalizationEnabled(context, !normEnabled) },
                    modifier = Modifier.fillMaxWidth(.94f).padding(top = 4.dp).semantics {
                        role = Role.Switch
                        toggleableState = ToggleableState(normEnabled)
                    },
                    colors = pillChipColors(active = normEnabled)
                )
            }
        }
    }
}

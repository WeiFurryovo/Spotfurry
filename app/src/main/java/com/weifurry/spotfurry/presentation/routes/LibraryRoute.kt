@file:OptIn(com.google.android.horologist.annotations.ExperimentalHorologistApi::class)

package com.weifurry.spotfurry.presentation.routes

import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.wear.compose.material.ChipDefaults
import androidx.wear.compose.material3.ScreenScaffold
import com.google.android.horologist.compose.layout.ScalingLazyColumn
import com.google.android.horologist.compose.layout.rememberResponsiveColumnState
import com.google.android.horologist.compose.material.Chip
import com.google.android.horologist.compose.material.Icon
import com.google.android.horologist.images.base.paintable.ImageVectorPaintable.Companion.asPaintable
import com.google.android.horologist.media.ui.material3.screens.entity.DefaultEntityScreenHeader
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
internal fun LibraryRoute(
    onOpenNowPlaying: () -> Unit,
    onOpenSpotifyLibrary: () -> Unit,
    onOpenLiked: () -> Unit,
    onOpenLocalFile: () -> Unit,
    onOpenOnlineAudio: () -> Unit,
    onSettings: () -> Unit
) {
    val column = rememberResponsiveColumnState(
        contentPadding = { PaddingValues(start = 8.dp, end = 8.dp, top = 8.dp, bottom = 48.dp) },
        verticalArrangement = Arrangement.spacedBy(8.dp)
    )
    val colors = browseColors()
    ScreenScaffold(scrollState = column.state, timeText = {}) {
        ScalingLazyColumn(column) {
            item { Icon(Icons.Filled.LibraryMusic.asPaintable(), null, Modifier.size(20.dp), tint = Color.White) }
            item { DefaultEntityScreenHeader("音乐库") }
            item {
                Chip("本地文件", onOpenLocalFile, icon = Icons.Filled.DownloadForOffline.asPaintable(), colors = colors)
            }
            item { Chip("歌单", onOpenSpotifyLibrary, icon = Icons.Filled.MusicNote.asPaintable(), colors = colors) }
            item { Chip("已点赞的歌曲", onOpenLiked, icon = Icons.Filled.Favorite.asPaintable(), colors = colors) }
            item { Chip("正在播放", onOpenNowPlaying, icon = Icons.Filled.GraphicEq.asPaintable(), colors = colors) }
            item { Chip("在线音频", onOpenOnlineAudio, icon = Icons.Filled.Public.asPaintable(), colors = colors) }
            item { Chip("设置", onSettings, icon = Icons.Filled.Settings.asPaintable(), colors = colors) }
        }
    }
}

@Composable
internal fun SettingsRoute(
    session: SpotifySession,
    onOpenSpotifyAccount: () -> Unit,
    onOpenPlayPlaySettings: () -> Unit,
    onOpenLocalFile: () -> Unit,
    onOpenLabTools: () -> Unit
) {
    val playPlay by PlayPlayStateBus.flow.collectAsStateWithLifecycle()
    val account by session.accountChanges.collectAsStateWithLifecycle()
    val column = rememberResponsiveColumnState(
        contentPadding = { PaddingValues(start = 8.dp, end = 8.dp, top = 20.dp, bottom = 48.dp) },
        verticalArrangement = Arrangement.spacedBy(8.dp)
    )
    val colors = browseColors()
    ScreenScaffold(scrollState = column.state, timeText = {}) {
        ScalingLazyColumn(column) {
            item { DefaultEntityScreenHeader("设置") }
            item(key = "account-$account") {
                Chip(
                    label = if (session.hasSession()) "Spotify 账号" else "登录 Spotify",
                    secondaryLabel = session.playbackAccess().label,
                    onClick = onOpenSpotifyAccount, icon = Icons.Filled.AccountCircle.asPaintable(),
                    largeIcon = true, colors = colors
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
            item { Chip("开发者选项", onOpenLabTools, icon = Icons.Filled.Tune.asPaintable(), colors = colors) }
        }
    }
}

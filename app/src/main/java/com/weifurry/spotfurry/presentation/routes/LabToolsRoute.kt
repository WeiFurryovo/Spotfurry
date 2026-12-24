package com.weifurry.spotfurry.presentation.routes

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.QueueMusic
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.filled.GraphicEq
import androidx.compose.material.icons.filled.CloudQueue
import androidx.compose.material.icons.filled.Security
import androidx.compose.material.icons.filled.Headphones
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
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
import com.weifurry.spotfurry.audio.AudioOutputPolicy
import com.weifurry.spotfurry.presentation.components.BannerTone
import com.weifurry.spotfurry.presentation.components.BatteryObservationCard
import com.weifurry.spotfurry.presentation.components.InfoBanner
import com.weifurry.spotfurry.presentation.components.MenuTile
import com.weifurry.spotfurry.presentation.components.SectionLabel
import com.weifurry.spotfurry.presentation.components.TileTone
import com.weifurry.spotfurry.presentation.model.Playlist
import com.weifurry.spotfurry.presentation.player.SpotfurryState
import com.weifurry.spotfurry.spotifynative.WatchDrmProbe

@Composable
internal fun LabToolsRoute(
    state: SpotfurryState,
    onOpenSpotifySoloist: () -> Unit,
    onOpenSpotifyNative: () -> Unit,
    onOpenSpotifyWidevine: () -> Unit,
    developerMode: Boolean,
    onDeveloperMode: (Boolean) -> Unit,
    onOpenLocalAudio: () -> Unit,
    onOpenAppleMusic: () -> Unit,
    onQueueLoaded: (Playlist) -> Unit,
    onBack: () -> Unit
) {
    val context = LocalContext.current
    val appContext = remember(context) { context.applicationContext }
    val listState = rememberTransformingLazyColumnState()
    val transformationSpec = rememberTransformationSpec()
    val drmReport = remember { WatchDrmProbe.inspect() }
    var headphonesOnly by remember(appContext) {
        mutableStateOf(AudioOutputPolicy.isHeadphonesOnly(appContext))
    }

    ScreenScaffold(
        scrollState = listState,
        edgeButton = {
            EdgeButton(
                onClick = onBack,
                buttonSize = EdgeButtonSize.ExtraSmall
            ) {
                Text("返回")
            }
        }
    ) { contentPadding ->
        TransformingLazyColumn(
            state = listState,
            contentPadding = contentPadding
        ) {
            item(key = "lab-tools-header") {
                ListHeader(
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .transformedHeight(this, transformationSpec)
                            .minimumVerticalContentPadding(
                                ListHeaderDefaults.minimumTopListContentPadding
                            ),
                    transformation = surfaceTransformation(transformationSpec)
                ) {
                    Text("开发者选项")
                }
            }
            item(key = "lab-section-local") {
                SectionLabel("本机工具")
            }
            item(key = "lab-headphones-only") {
                MenuTile(
                    title = "仅蓝牙耳机播放",
                    subtitle =
                        if (headphonesOnly) {
                            "已开启 · 阻止内置扬声器外放"
                        } else {
                            "已关闭 · 允许内置扬声器直接外放"
                        },
                    icon =
                        if (headphonesOnly) {
                            Icons.Filled.Headphones
                        } else {
                            Icons.AutoMirrored.Filled.VolumeUp
                        },
                    tone = if (headphonesOnly) TileTone.PRIMARY else TileTone.DEFAULT,
                    onClick = {
                        val next = !headphonesOnly
                        AudioOutputPolicy.setHeadphonesOnly(appContext, next)
                        headphonesOnly = next
                    },
                    transformationSpec = transformationSpec
                )
            }
            item(key = "lab-local-audio") {
                MenuTile(
                    title = "手表本地试听",
                    subtitle = "内置离线样音 · 非 Spotify",
                    icon = Icons.Filled.GraphicEq,
                    onClick = onOpenLocalAudio,
                    transformationSpec = transformationSpec
                )
            }
            item(key = "power-observation") { BatteryObservationCard(transformationSpec) }
            item(key = "lab-section-experiments") { SectionLabel("实验功能") }
            item(key = "lab-options") {
                MenuTile(
                    title = if (developerMode) "隐藏实验入口" else "显示实验入口",
                    subtitle = "仅本次使用，含歌曲详情页",
                    icon = Icons.Filled.Security,
                    onClick = { onDeveloperMode(!developerMode) },
                    transformationSpec = transformationSpec
                )
            }
            if (developerMode) {
                item(key = "spotify-soloist") {
                    MenuTile(
                        title = "云端 Soloist 播放",
                        subtitle = "需独立服务器 · 未验收",
                        icon = Icons.Filled.CloudQueue,
                        tone = TileTone.INFO,
                        onClick = onOpenSpotifySoloist,
                        transformationSpec = transformationSpec
                    )
                }
                item(key = "spotify-native") {
                    MenuTile(
                        title = "原生播放实验",
                        subtitle = "设备兼容性待确认",
                        icon = Icons.Filled.Headphones,
                        tone = TileTone.DEFAULT,
                        onClick = onOpenSpotifyNative,
                        transformationSpec = transformationSpec
                    )
                }
                item(key = "spotify-widevine") {
                    MenuTile(
                        title = "Widevine 播放",
                        subtitle = "需设备支持 · 未验收",
                        icon = Icons.Filled.Security,
                        tone = TileTone.DEFAULT,
                        onClick = onOpenSpotifyWidevine,
                        transformationSpec = transformationSpec
                    )
                }
            }
            item(key = "lab-apple-music") {
                MenuTile(
                    title = "Apple Music 实验",
                    subtitle = "MusicKit SDK 检测",
                    icon = Icons.Filled.MusicNote,
                    onClick = onOpenAppleMusic,
                    transformationSpec = transformationSpec
                )
            }
            item(key = "lab-section-drm") {
                SectionLabel("硬件与 DRM 检测")
            }
            item(key = "lab-drm-report") {
                InfoBanner(
                    title = "Widevine / ABI 检测",
                    body = drmReport.summary(),
                    tone = if (drmReport.widevineSupported) BannerTone.SUCCESS else BannerTone.NEUTRAL
                )
            }
            item(key = "lab-section-demo-playlists") {
                SectionLabel("界面演示歌单（无声）")
            }
            state.playlists.forEach { playlist ->
                item(key = "lab-playlist-${playlist.id}") {
                    MenuTile(
                        title = playlist.name,
                        subtitle = "${playlist.tracks.size} 首 · ${playlist.subtitle}",
                        icon = Icons.AutoMirrored.Filled.QueueMusic,
                        tone = TileTone.SUBTLE,
                        onClick = { onQueueLoaded(playlist) },
                        transformationSpec = transformationSpec
                    )
                }
            }
        }
    }
}

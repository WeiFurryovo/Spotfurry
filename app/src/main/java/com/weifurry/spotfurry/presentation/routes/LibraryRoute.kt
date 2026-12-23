package com.weifurry.spotfurry.presentation.routes

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Cast
import androidx.compose.material.icons.filled.CloudQueue
import androidx.compose.material.icons.filled.Headphones
import androidx.compose.material.icons.filled.LibraryMusic
import androidx.compose.material.icons.filled.Security
import androidx.compose.material.icons.filled.Tune
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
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
import com.weifurry.spotfurry.presentation.components.MenuTile
import com.weifurry.spotfurry.presentation.components.SectionLabel
import com.weifurry.spotfurry.presentation.components.TileTone

@Composable
internal fun LibraryRoute(
    onOpenNowPlaying: () -> Unit,
    onOpenSpotifyAccount: () -> Unit,
    onOpenSpotifyLibrary: () -> Unit,
    onOpenSpotifySoloist: () -> Unit,
    onOpenSpotifyNative: () -> Unit,
    onOpenSpotifyWidevine: () -> Unit,
    onOpenLabTools: () -> Unit
) {
    val listState = rememberTransformingLazyColumnState()
    val transformationSpec = rememberTransformationSpec()

    ScreenScaffold(
        scrollState = listState,
        edgeButton = {
            EdgeButton(
                onClick = onOpenNowPlaying,
                buttonSize = EdgeButtonSize.ExtraSmall
            ) {
                Text("播放器")
            }
        }
    ) { contentPadding ->
        TransformingLazyColumn(
            state = listState,
            contentPadding = contentPadding
        ) {
            item(key = "library-header") {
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
                    Text("音乐库")
                }
            }
            item(key = "library-section-spotify") {
                SectionLabel("Spotify")
            }
            item(key = "spotify-library") {
                MenuTile(
                    title = "Spotify 音乐库",
                    subtitle = "我的歌单 · 已喜欢的歌曲",
                    icon = Icons.Filled.LibraryMusic,
                    tone = TileTone.PRIMARY,
                    onClick = onOpenSpotifyLibrary,
                    transformationSpec = transformationSpec
                )
            }
            item(key = "spotify-soloist") {
                MenuTile(
                    title = "云端 Soloist 播放",
                    subtitle = "个人服务器 · 官方引擎免 Widevine",
                    icon = Icons.Filled.CloudQueue,
                    tone = TileTone.INFO,
                    onClick = onOpenSpotifySoloist,
                    transformationSpec = transformationSpec
                )
            }
            item(key = "spotify-native") {
                MenuTile(
                    title = "手表独立播放",
                    subtitle = "librespot · Premium 免 Widevine",
                    icon = Icons.Filled.Headphones,
                    tone = TileTone.DEFAULT,
                    onClick = onOpenSpotifyNative,
                    transformationSpec = transformationSpec
                )
            }
            item(key = "spotify-widevine") {
                MenuTile(
                    title = "Widevine 播放",
                    subtitle = "免费/付费通用 · 需系统 Widevine",
                    icon = Icons.Filled.Security,
                    tone = TileTone.DEFAULT,
                    onClick = onOpenSpotifyWidevine,
                    transformationSpec = transformationSpec
                )
            }
            item(key = "spotify-account") {
                MenuTile(
                    title = "遥控与账号",
                    subtitle = "扫码登录 · 遥控手机/电脑",
                    icon = Icons.Filled.Cast,
                    tone = TileTone.DEFAULT,
                    onClick = onOpenSpotifyAccount,
                    transformationSpec = transformationSpec
                )
            }
            item(key = "library-section-more") {
                SectionLabel("更多")
            }
            item(key = "lab-tools") {
                MenuTile(
                    title = "实验与本机工具",
                    subtitle = "本地试听 · 硬件检测 · 演示歌单",
                    icon = Icons.Filled.Tune,
                    tone = TileTone.SUBTLE,
                    onClick = onOpenLabTools,
                    transformationSpec = transformationSpec
                )
            }
        }
    }
}

package com.weifurry.spotfurry.presentation.routes

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.Public
import com.weifurry.spotfurry.data.spotify.SpotifySession
import com.weifurry.spotfurry.playback.playbackAccess
import androidx.compose.material.icons.filled.Cast
import androidx.compose.material.icons.filled.LibraryMusic
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material.icons.filled.Tune
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.weifurry.spotfurry.playplay.PlayPlayStateBus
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
    onOpenPlayPlaySettings: () -> Unit,
    onOpenLocalFile: () -> Unit,
    onOpenOnlineAudio: () -> Unit,
    session: SpotifySession,
    onOpenLabTools: () -> Unit
) {
    val access = session.playbackAccess()
    val playPlay by PlayPlayStateBus.flow.collectAsStateWithLifecycle()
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
            item(key = "spotify-account") {
                MenuTile(
                    title = "遥控与账号",
                    subtitle = access.label,
                    icon = Icons.Filled.Cast,
                    tone = TileTone.DEFAULT,
                    onClick = onOpenSpotifyAccount,
                    transformationSpec = transformationSpec
                )
            }
            item(key = "playplay-settings") {
                MenuTile(
                    title = "PlayPlay v5 本机播放",
                    subtitle = when {
                        !playPlay.enabled -> "已关闭 · 需确认风险开启"
                        playPlay.authorized -> "已开启 · Desktop 已授权"
                        else -> "已开启 · 待扫码授权"
                    },
                    icon = Icons.Filled.MusicNote,
                    tone = if (playPlay.enabled && playPlay.authorized) TileTone.PRIMARY else TileTone.DEFAULT,
                    onClick = onOpenPlayPlaySettings,
                    transformationSpec = transformationSpec
                )
            }
            item(key = "library-section-more") {
                SectionLabel("本机")
            }
            item(key = "local-document") {
                MenuTile(
                    title = "本地文件",
                    subtitle = "选择本机音频 · 由手表播放",
                    icon = Icons.Filled.FolderOpen,
                    onClick = onOpenLocalFile,
                    transformationSpec = transformationSpec
                )
            }
            item(key = "online-audio") {
                MenuTile(
                    title = "在线音频",
                    subtitle = "HLS · DASH · Widevine",
                    icon = Icons.Filled.Public,
                    onClick = onOpenOnlineAudio,
                    transformationSpec = transformationSpec
                )
            }
            item(key = "lab-tools") {
                MenuTile(
                    title = "开发者选项",
                    subtitle = "试听 · 耗电观察 · 演示",
                    icon = Icons.Filled.Tune,
                    tone = TileTone.SUBTLE,
                    onClick = onOpenLabTools,
                    transformationSpec = transformationSpec
                )
            }
        }
    }
}

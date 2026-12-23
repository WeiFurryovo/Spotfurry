package com.weifurry.spotfurry.presentation.routes

import androidx.compose.foundation.layout.fillMaxWidth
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
import com.weifurry.spotfurry.presentation.components.TrackCard
import com.weifurry.spotfurry.presentation.model.Playlist
import com.weifurry.spotfurry.presentation.player.SpotfurryState

@Composable
internal fun LibraryRoute(
    state: SpotfurryState,
    onOpenNowPlaying: () -> Unit,
    onOpenAppleMusic: () -> Unit,
    onOpenSpotifyAccount: () -> Unit,
    onOpenSpotifyLibrary: () -> Unit,
    onOpenSpotifyNative: () -> Unit,
    onOpenSpotifyWidevine: () -> Unit,
    onOpenLocalAudio: () -> Unit,
    onQueueLoaded: (Playlist) -> Unit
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
            item(key = "spotify-library") {
                TrackCard(
                    title = "Spotify 音乐库",
                    body = "我的歌单 · 已喜欢的歌曲",
                    onClick = onOpenSpotifyLibrary,
                    transformationSpec = transformationSpec
                )
            }
            item(key = "spotify-widevine") {
                TrackCard(
                    title = "Spotify Widevine 播放",
                    body = "免费/付费通用 · Flutify 同款 · 需系统 Widevine",
                    onClick = onOpenSpotifyWidevine,
                    transformationSpec = transformationSpec
                )
            }
            item(key = "spotify-native") {
                TrackCard(
                    title = "Spotify 本机播放",
                    body = "librespot 独立播放 · Premium · 免 Widevine",
                    onClick = onOpenSpotifyNative,
                    transformationSpec = transformationSpec
                )
            }
            item(key = "spotify-account") {
                TrackCard(
                    title = "Spotify 遥控与账号",
                    body = "扫码登录、授权状态与设备遥控",
                    onClick = onOpenSpotifyAccount,
                    transformationSpec = transformationSpec
                )
            }
            item(key = "local-audio") {
                TrackCard(
                    title = "手表本地试听",
                    body = "两段离线样音 · 非 Spotify",
                    onClick = onOpenLocalAudio,
                    transformationSpec = transformationSpec
                )
            }
            item(key = "fixed-playlists") {
                TrackCard(
                    title = "演示歌单",
                    body = "${state.playlists.size} 个预置歌单，仅演示界面，不会出声",
                    transformationSpec = transformationSpec
                )
            }
            item(key = "apple-music") {
                TrackCard(
                    title = "Apple Music 实验",
                    body = "检测 MusicKit SDK，登录后测试在手表内在线播放",
                    onClick = onOpenAppleMusic,
                    transformationSpec = transformationSpec
                )
            }
            state.playlists.forEach { playlist ->
                item(key = "playlist-${playlist.id}") {
                    TrackCard(
                        title = playlist.name,
                        body = "${playlist.subtitle}\n共 ${playlist.tracks.size} 首歌",
                        onClick = { onQueueLoaded(playlist) },
                        transformationSpec = transformationSpec
                    )
                }
            }
        }
    }
}

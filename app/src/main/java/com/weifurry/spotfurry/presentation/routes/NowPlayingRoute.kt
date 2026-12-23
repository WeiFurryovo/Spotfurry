package com.weifurry.spotfurry.presentation.routes

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.QueueMusic
import androidx.compose.material.icons.automirrored.filled.VolumeDown
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.FavoriteBorder
import androidx.compose.material.icons.filled.LibraryMusic
import androidx.compose.material.icons.filled.Repeat
import androidx.compose.material.icons.filled.Shuffle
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
import com.weifurry.spotfurry.presentation.components.BannerTone
import com.weifurry.spotfurry.presentation.components.InfoBanner
import com.weifurry.spotfurry.presentation.components.MenuTile
import com.weifurry.spotfurry.presentation.components.TileTone
import com.weifurry.spotfurry.presentation.components.TransportCluster
import com.weifurry.spotfurry.presentation.model.RepeatMode
import com.weifurry.spotfurry.presentation.player.SpotfurryState

@Composable
internal fun NowPlayingRoute(
    state: SpotfurryState,
    onTogglePlayPause: () -> Unit,
    onSkipNext: () -> Unit,
    onSkipPrevious: () -> Unit,
    onToggleShuffle: () -> Unit,
    onCycleRepeat: () -> Unit,
    onVolumeChange: (Int) -> Unit,
    onOpenQueue: () -> Unit,
    onOpenLibrary: () -> Unit
) {
    val listState = rememberTransformingLazyColumnState()
    val transformationSpec = rememberTransformationSpec()

    ScreenScaffold(
        scrollState = listState,
        edgeButton = {
            EdgeButton(
                onClick = if (state.isSpotifyNotice) onOpenLibrary else onTogglePlayPause,
                buttonSize = EdgeButtonSize.ExtraSmall
            ) {
                Text(if (state.isSpotifyNotice) "音乐库" else if (state.isPlaying) "暂停" else "播放")
            }
        }
    ) { contentPadding ->
        TransformingLazyColumn(
            state = listState,
            contentPadding = contentPadding
        ) {
            item(key = "now-playing-header") {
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
                    Text("当前播放")
                }
            }
            item(key = "now-playing-track") {
                InfoBanner(
                    title = state.currentTrack.title,
                    body = "${state.currentTrack.artist}\n${state.playbackSummary}",
                    tone = if (state.isPlaying) BannerTone.SUCCESS else BannerTone.NEUTRAL,
                    badge = state.playbackLabel
                )
            }
            if (state.isSpotifyNotice) return@TransformingLazyColumn
            item(key = "transport") {
                TransportCluster(
                    isPlaying = state.isPlaying,
                    canPrevious = true,
                    canNext = true,
                    onPrevious = onSkipPrevious,
                    onPlayPause = onTogglePlayPause,
                    onNext = onSkipNext
                )
            }
            if (!state.isSpotifyPlayback) {
                item(key = "like") {
                    MenuTile(
                        title = if (state.isLiked) "已喜欢" else "喜欢歌曲",
                        subtitle = "仅收藏演示歌曲",
                        icon = if (state.isLiked) Icons.Filled.Favorite else Icons.Filled.FavoriteBorder,
                        tone = if (state.isLiked) TileTone.PRIMARY else TileTone.DEFAULT,
                        onClick = state::toggleLike,
                        transformationSpec = transformationSpec
                    )
                }
            }
            item(key = "shuffle") {
                MenuTile(
                    title = if (state.shuffleEnabled) "随机已开" else "随机已关",
                    subtitle = "模式：${state.repeatMode.label}",
                    icon = Icons.Filled.Shuffle,
                    tone = if (state.shuffleEnabled) TileTone.PRIMARY else TileTone.DEFAULT,
                    onClick = onToggleShuffle,
                    transformationSpec = transformationSpec
                )
            }
            item(key = "repeat") {
                MenuTile(
                    title = "重复播放",
                    subtitle = "当前模式：${state.repeatMode.label}",
                    icon = Icons.Filled.Repeat,
                    tone = if (state.repeatMode != RepeatMode.Off) TileTone.DEFAULT else TileTone.SUBTLE,
                    onClick = onCycleRepeat,
                    transformationSpec = transformationSpec
                )
            }
            if (state.volumePercent != null) {
                item(key = "volume-up") {
                    MenuTile(
                        title = "音量 +5",
                        subtitle = "当前音量 ${state.volumePercent}%",
                        icon = Icons.AutoMirrored.Filled.VolumeUp,
                        onClick = { onVolumeChange(5) },
                        transformationSpec = transformationSpec
                    )
                }
                item(key = "volume-down") {
                    MenuTile(
                        title = "音量 -5",
                        subtitle = "当前音量 ${state.volumePercent}%",
                        icon = Icons.AutoMirrored.Filled.VolumeDown,
                        onClick = { onVolumeChange(-5) },
                        transformationSpec = transformationSpec
                    )
                }
            }
            item(key = "open-queue") {
                MenuTile(
                    title = "打开队列",
                    subtitle = if (state.isSpotifyPlayback) "仅显示当前遥控曲目" else "队列中共有 ${state.queue.size} 首歌",
                    icon = Icons.AutoMirrored.Filled.QueueMusic,
                    onClick = onOpenQueue,
                    transformationSpec = transformationSpec
                )
            }
            item(key = "open-library") {
                MenuTile(
                    title = "浏览音乐库",
                    subtitle = "切换到新的播放列表",
                    icon = Icons.Filled.LibraryMusic,
                    onClick = onOpenLibrary,
                    transformationSpec = transformationSpec
                )
            }
        }
    }
}

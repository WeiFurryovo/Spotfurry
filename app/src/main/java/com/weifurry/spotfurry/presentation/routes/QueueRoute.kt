package com.weifurry.spotfurry.presentation.routes

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.GraphicEq
import androidx.compose.material.icons.filled.MusicNote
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
import com.weifurry.spotfurry.presentation.components.TileTone
import com.weifurry.spotfurry.presentation.model.Track
import com.weifurry.spotfurry.presentation.player.SpotfurryState
import com.weifurry.spotfurry.presentation.player.RemoteCommandQueue.Tap
import com.weifurry.spotfurry.presentation.player.blockedBy

@Composable
internal fun QueueRoute(
    state: SpotfurryState,
    onSkipNext: () -> Unit,
    onSelectTrack: (Track) -> Unit
) {
    val listState = rememberTransformingLazyColumnState()
    val transformationSpec = rememberTransformationSpec()

    ScreenScaffold(
        scrollState = listState,
        edgeButton = {
            if (!state.isSpotifyNotice && state.queue.isNotEmpty() && !Tap.Next.blockedBy(state)) {
                EdgeButton(
                    onClick = onSkipNext,
                    buttonSize = EdgeButtonSize.ExtraSmall
                ) {
                    Text("跳过")
                }
            }
        }
    ) { contentPadding ->
        TransformingLazyColumn(
            state = listState,
            contentPadding = contentPadding
        ) {
            item(key = "queue-header") {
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
                    Text(if (state.isSpotifyPlayback) "Spotify 遥控" else "演示队列")
                }
            }
            state.queue.forEach { track ->
                val isCurrent = track.id == state.currentTrack.id && !state.isSpotifyNotice
                item(key = "queue-${track.id}") {
                    MenuTile(
                        title = track.title,
                        subtitle =
                            when {
                                state.isSpotifyNotice -> track.artist
                                isCurrent -> "${state.playbackLabel} · ${track.artist} · ${track.durationLabel}"
                                else -> "${track.artist} · ${track.durationLabel}"
                            },
                        icon = if (isCurrent) Icons.Filled.GraphicEq else Icons.Filled.MusicNote,
                        tone = if (isCurrent) TileTone.PRIMARY else TileTone.DEFAULT,
                        onClick = { onSelectTrack(track) },
                        transformationSpec = transformationSpec
                    )
                }
            }
        }
    }
}

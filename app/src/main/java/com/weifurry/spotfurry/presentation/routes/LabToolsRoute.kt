@file:OptIn(com.google.android.horologist.annotations.ExperimentalHorologistApi::class)

package com.weifurry.spotfurry.presentation.routes

import android.os.Build
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.QueueMusic
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.GraphicEq
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material.icons.filled.Public
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.material3.ScreenScaffold
import androidx.wear.compose.material3.Text
import com.google.android.horologist.compose.layout.ScalingLazyColumn
import com.google.android.horologist.compose.material.Chip
import com.google.android.horologist.images.base.paintable.ImageVectorPaintable.Companion.asPaintable
import com.weifurry.spotfurry.audio.AheadStatus
import com.weifurry.spotfurry.audio.continuationProbe
import com.weifurry.spotfurry.connect.ReceiverSettings
import com.weifurry.spotfurry.data.spotify.SpotifyLibraryClient
import com.weifurry.spotfurry.data.spotify.SpotifySession
import com.weifurry.spotfurry.playplay.PlayPlayStateBus
import com.weifurry.spotfurry.presentation.components.SectionLabel
import com.weifurry.spotfurry.presentation.model.Playlist
import com.weifurry.spotfurry.presentation.player.SpotfurryState
import com.weifurry.spotfurry.presentation.theme.SpotfurryColors

@Composable
internal fun LabToolsRoute(
    state: SpotfurryState,
    session: SpotifySession,
    library: SpotifyLibraryClient,
    onOpenLocalFile: () -> Unit,
    onOpenOnlineAudio: () -> Unit,
    onOpenLocalAudio: () -> Unit,
    onOpenAppleMusic: () -> Unit,
    onOpenWidevine: () -> Unit,
    onQueueLoaded: (Playlist) -> Unit
) {
    val receiverReport by ReceiverSettings.status.collectAsStateWithLifecycle()
    val playPlay by PlayPlayStateBus.flow.collectAsStateWithLifecycle()
    val account by session.accountChanges.collectAsStateWithLifecycle()
    val diagnostics = rememberLibraryDiagnostics(session, library, account, playPlay)
    val timing by continuationProbe.latest.collectAsStateWithLifecycle()

    val column = rememberBrowseColumn()
    val colors = browseColors()
    ScreenScaffold(scrollState = column.state, timeText = {}) {
        ScalingLazyColumn(column, Modifier.background(SpotfurryColors.OledBlack)) {
            item(key = "header") { BrowseHeading("关于与工具") }
            item(key = "about-info") {
                val model = Build.MODEL.orEmpty().trim().ifBlank { "Spotfurry" }
                Text(
                    "Spotfurry · $model",
                    modifier = Modifier.fillMaxWidth(.86f),
                    textAlign = TextAlign.Center,
                    style = MaterialTheme.typography.bodySmall,
                    color = SpotfurryColors.TextSecondary
                )
            }
            receiverReport.code?.let { code ->
                item(key = "receiver-code") {
                    Text(
                        "遥控诊断：$code",
                        modifier = Modifier.fillMaxWidth(.86f),
                        textAlign = TextAlign.Center,
                        style = MaterialTheme.typography.bodySmall,
                        color = SpotfurryColors.TextSecondary
                    )
                }
            }
            libraryDiagnosticRows(diagnostics)
            timing?.let { sample ->
                item(key = "continuation-timing") {
                    val target = if (sample.outputMs != null) "输出回调" else "播放就绪"
                    val ahead = when (sample.ahead) {
                        AheadStatus.COLD -> "未提前准备"
                        AheadStatus.READY -> "已复用预备项"
                        AheadStatus.LATE -> "预备未完成"
                        AheadStatus.FAILED -> "预备失败"
                    }
                    Text(
                        "续播至$target ${sample.totalMs} ms · $ahead",
                        modifier = Modifier.fillMaxWidth(.86f),
                        textAlign = TextAlign.Center,
                        style = MaterialTheme.typography.bodySmall,
                        color = SpotfurryColors.TextSecondary
                    )
                }
            }
            item(key = "sec-tools") { SectionLabel("实验与工具") }
            item(key = "lab-local-file") {
                Chip("本地文件", onOpenLocalFile, icon = Icons.Filled.FolderOpen.asPaintable(), colors = colors)
            }
            item(key = "lab-online-audio") {
                Chip("在线音频", onOpenOnlineAudio, icon = Icons.Filled.Public.asPaintable(), colors = colors)
            }
            item(key = "lab-local-audio") {
                Chip("本地试听样音", onOpenLocalAudio, icon = Icons.Filled.GraphicEq.asPaintable(), colors = colors)
            }
            item(key = "lab-widevine") {
                Chip("Widevine 检测", onOpenWidevine, icon = Icons.Filled.Lock.asPaintable(), colors = colors)
            }
            item(key = "lab-apple-music") {
                Chip("Apple Music 实验", onOpenAppleMusic, icon = Icons.Filled.MusicNote.asPaintable(), colors = colors)
            }
            item(key = "sec-demo") { SectionLabel("演示歌单") }
            state.playlists.forEach { playlist ->
                item(key = "lab-playlist-${playlist.id}") {
                    Chip(
                        label = playlist.name,
                        secondaryLabel = "${playlist.tracks.size} 首",
                        icon = Icons.AutoMirrored.Filled.QueueMusic.asPaintable(),
                        colors = colors,
                        onClick = { onQueueLoaded(playlist) }
                    )
                }
            }
        }
    }
}

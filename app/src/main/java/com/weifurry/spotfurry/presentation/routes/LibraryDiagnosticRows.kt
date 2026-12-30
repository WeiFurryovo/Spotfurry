@file:OptIn(com.google.android.horologist.annotations.ExperimentalHorologistApi::class)

package com.weifurry.spotfurry.presentation.routes

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextAlign
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.wear.compose.foundation.lazy.ScalingLazyListScope
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.material3.Text
import com.google.android.horologist.compose.material.Chip
import com.google.android.horologist.images.base.paintable.ImageVectorPaintable.Companion.asPaintable
import com.weifurry.spotfurry.data.spotify.LibraryAccounts
import com.weifurry.spotfurry.data.spotify.LibraryOrigin
import com.weifurry.spotfurry.data.spotify.LibraryRead
import com.weifurry.spotfurry.data.spotify.LibraryReport
import com.weifurry.spotfurry.data.spotify.LibraryStatus
import com.weifurry.spotfurry.data.spotify.SpotifyLibraryClient
import com.weifurry.spotfurry.data.spotify.SpotifySession
import com.weifurry.spotfurry.playplay.PlayPlayToggleSnapshot
import com.weifurry.spotfurry.playplay.PlaylistScanReason
import com.weifurry.spotfurry.playplay.libraryRevision

internal class LibraryDiagnosticUi(val reports: Map<LibraryRead, LibraryReport>?, val toggle: () -> Unit)

@Composable
internal fun rememberLibraryDiagnostics(
    session: SpotifySession, library: SpotifyLibraryClient, account: Long, local: PlayPlayToggleSnapshot
): LibraryDiagnosticUi {
    val owner = LibraryAccounts(account, local.libraryRevision)
    var expanded by remember(library, owner) { mutableStateOf(false) }
    val reports by library.diagnostics.flow.collectAsStateWithLifecycle()
    val visible = when {
        !expanded -> null
        owner != library.accounts(session) || !library.diagnostics.belongsTo(owner) -> emptyMap()
        else -> reports
    }
    return LibraryDiagnosticUi(visible) { expanded = !expanded }
}

internal fun ScalingLazyListScope.libraryDiagnosticRows(ui: LibraryDiagnosticUi) {
    item(key = "library-diagnostics") {
        Chip("音乐库诊断", ui.toggle, secondaryLabel = "仅查看 · 不发请求", colors = browseColors(),
            icon = (if (ui.reports == null) Icons.Filled.ExpandMore else Icons.Filled.ExpandLess).asPaintable())
    }
    val reports = ui.reports ?: return
    item { DiagnosticLine(if (reports.isEmpty()) "本次还没有读取记录" else "本次各项最近读取") }
    for (read in LibraryRead.entries) {
        val report = reports[read] ?: continue
        item(key = "diagnostics-$read") { DiagnosticLine(report.summary(read)) }
        report.scan?.let { scan ->
            item { DiagnosticLine("原始 ${scan.rawCount}/${scan.totalRawLength ?: "?"} · 歌单 ${scan.playlistCount}") }
            item { DiagnosticLine("${scan.pages} 批 · ${scan.reason.label()}") }
        }
    }
}

@Composable
private fun DiagnosticLine(message: String) {
    Text(message, modifier = Modifier.fillMaxWidth(.86f), textAlign = TextAlign.Center,
        color = Color.White, style = MaterialTheme.typography.bodySmall)
}

internal fun LibraryReport.summary(read: LibraryRead): String {
    val title = when (read) {
        LibraryRead.PLAYLISTS -> "歌单目录"
        LibraryRead.LIKES -> "已点赞"
        LibraryRead.PLAYLIST_TRACKS -> "歌单曲目"
        LibraryRead.SAVED_ALBUMS -> "收藏专辑"
        LibraryRead.ALBUM_TRACKS -> "专辑曲目"
        LibraryRead.TRACK_SEARCH -> "搜索歌曲"
        LibraryRead.ALBUM_SEARCH -> "搜索专辑"
    }
    val source = if (origin == LibraryOrigin.LOCAL) "本机" else "Web"
    val outcome = when (status) {
        LibraryStatus.OK -> "读取成功"
        LibraryStatus.LIMITED -> "扫描受限"
        LibraryStatus.HTTP -> "HTTP $http"
        LibraryStatus.LOGIN -> "登录不可用"
        LibraryStatus.SCOPE -> "缺少权限"
        LibraryStatus.DATA -> "数据异常"
        LibraryStatus.NETWORK -> "网络异常"
        LibraryStatus.UNAVAILABLE -> "来源不可用"
        LibraryStatus.STALE -> "接口已过期"
        LibraryStatus.FAILED -> "未完成"
    }
    return "$title · $source\n$outcome"
}

internal fun PlaylistScanReason.label() = when (this) {
    PlaylistScanReason.TOTAL -> "已读到总数"
    PlaylistScanReason.NOT_TRUNCATED -> "没有续页"
    PlaylistScanReason.LOOKAHEAD -> "还有下一页"
    PlaylistScanReason.PAGE_LIMIT -> "达到扫描上限"
    PlaylistScanReason.NO_PROGRESS -> "续页无进展"
    PlaylistScanReason.LENGTH_CONFLICT -> "总数冲突"
    PlaylistScanReason.OFFSET_OVERFLOW -> "偏移超限"
    PlaylistScanReason.INVALID_CHUNK -> "目录格式异常"
    PlaylistScanReason.INVALID_QUERY -> "分页参数异常"
}

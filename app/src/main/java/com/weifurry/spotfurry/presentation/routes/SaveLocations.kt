@file:OptIn(com.google.android.horologist.annotations.ExperimentalHorologistApi::class)

package com.weifurry.spotfurry.presentation.routes

import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.QueueMusic
import androidx.compose.material.icons.filled.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.wear.compose.material3.Dialog
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.material3.ScreenScaffold
import androidx.wear.compose.material3.Text
import com.google.android.horologist.compose.layout.ScalingLazyColumn
import com.google.android.horologist.compose.material.Chip
import com.google.android.horologist.compose.material.Icon
import com.google.android.horologist.images.base.paintable.BitmapPaintable.Companion.asPaintable
import com.google.android.horologist.images.base.paintable.ImageVectorPaintable.Companion.asPaintable
import com.google.android.horologist.media.ui.material3.components.MediaArtwork
import com.google.android.horologist.media.ui.material3.components.display.MessageMediaDisplay
import com.weifurry.spotfurry.data.spotify.SpotifyLibraryClient
import com.weifurry.spotfurry.data.spotify.SpotifyLibraryPlaylist
import com.weifurry.spotfurry.data.spotify.SpotifyLibraryQuery
import com.weifurry.spotfurry.data.spotify.SpotifyLibrarySource.LikedSongs
import com.weifurry.spotfurry.data.spotify.SpotifyPlaybackClient
import com.weifurry.spotfurry.data.spotify.SpotifySession
import com.weifurry.spotfurry.data.spotify.SpotifySessionException
import com.weifurry.spotfurry.data.spotify.isSpotifyTrackPage
import com.weifurry.spotfurry.data.spotify.spotifyLibraryHint
import com.weifurry.spotfurry.presentation.components.HomePlaylistShelf
import com.weifurry.spotfurry.presentation.components.PlayerAction
import com.weifurry.spotfurry.presentation.components.rememberSpotifyArtwork
import com.weifurry.spotfurry.presentation.theme.SpotfurryColors
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

internal class SaveActions(val button: PlayerAction, val openLocations: () -> Unit)

private const val READ_LIKES = "user-library-read"
private const val WRITE_LIKES = "user-library-modify"
private const val WRITE_PUBLIC = "playlist-modify-public"
private const val WRITE_PRIVATE = "playlist-modify-private"

// Missing visibility isn't proof of a private playlist. Spotify still checks ownership on write.
private fun SpotifyLibraryPlaylist.writeScope(grants: Set<String>): String? = when (isPublic) {
    true -> WRITE_PUBLIC.takeIf { it in grants }
    false -> WRITE_PRIVATE.takeIf { it in grants }
    null -> WRITE_PRIVATE.takeIf { WRITE_PUBLIC in grants && WRITE_PRIVATE in grants }
}

// One instance per composition, account generation and track. A null playlist means Liked Songs.
internal class TrackSaves(private val session: SpotifySession, val account: Long, trackUrl: String) {
    private val valid = isSpotifyTrackPage(trackUrl)
    fun current() = valid && session.accountGeneration() == account
    val grants get() = if (current()) session.grantedScopes().orEmpty() else emptySet()
    var pending by mutableStateOf<String?>(null)
        private set
    private var liked by mutableStateOf<Boolean?>(null)
    private var added by mutableStateOf(emptySet<String>())
    var readError by mutableStateOf<String?>(null)
        private set

    fun confirmed(playlist: SpotifyLibraryPlaylist?) = current() &&
        (if (playlist == null) liked == true else playlist.id in added)

    suspend fun read(active: () -> Boolean, send: suspend (String) -> Result<Boolean>) {
        if (!active() || READ_LIKES !in grants || pending == LikedSongs.webUrl) return
        val before = liked
        val result = session.authorized(READ_LIKES) { token ->
            if (active() && current()) send(token) else Result.failure(SpotifySessionException("CHANGED"))
        }
        // A slow read must not undo a successful save made while it was in flight.
        if (current() && liked == before) {
            liked = result.getOrNull()
            readError = result.exceptionOrNull()?.spotifyLibraryHint()
        }
    }

    suspend fun add(
        playlist: SpotifyLibraryPlaylist?, active: () -> Boolean, send: suspend (String) -> Result<Unit>
    ): String? {
        if (!active() || !current() || pending != null || confirmed(playlist)) return null
        val granted = grants
        val scope = if (playlist == null) WRITE_LIKES.takeIf { it in granted }
            else playlist.writeScope(granted)
        if (scope == null) return "未授权写入此位置"
        pending = playlist?.id ?: LikedSongs.webUrl
        try {
            val result = session.authorized(scope) { token ->
                if (active() && current()) send(token) else Result.failure(SpotifySessionException("CHANGED"))
            }
            if (!current()) return null
            result.onSuccess {
                if (playlist == null) {
                    liked = true
                    readError = null
                } else added = added + playlist.id
            }
            return result.exceptionOrNull()?.spotifyLibraryHint()
        } finally {
            pending = null
        }
    }
}

@Composable
internal fun rememberSaveActions(
    session: SpotifySession, api: SpotifyPlaybackClient, trackUrl: String, active: Boolean, account: Long
): SaveActions {
    // The caller passes the account that produced the currently visible track.
    return key(session, account, api, trackUrl) {
        val context = LocalContext.current
        val lifecycle = LocalLifecycleOwner.current.lifecycle
        val lifecycleState by lifecycle.currentStateFlow.collectAsState()
        val foreground by rememberUpdatedState(active && lifecycleState.isAtLeast(Lifecycle.State.RESUMED))
        val scope = rememberCoroutineScope()
        val saves = remember { TrackSaves(session, account, trackUrl) }
        var open by remember { mutableStateOf(false) }
        fun current() = foreground && scope.isActive && saves.current() &&
            lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
        fun show() { if (current()) open = true }
        fun save(playlist: SpotifyLibraryPlaylist?) {
            if (!current()) return
            scope.launch {
                val error = saves.add(playlist, ::current) { token ->
                    if (playlist == null) api.saveTrack(token, trackUrl)
                    else api.addToPlaylist(token, trackUrl, playlist.id)
                }
                if (error != null && current()) Toast.makeText(context, error, Toast.LENGTH_SHORT).show()
            }
        }

        val grants = saves.grants
        LaunchedEffect(foreground, READ_LIKES in grants) {
            saves.read(::current) { api.isSaved(it, trackUrl) }
        }
        Dialog(open, { open = false }) {
            SaveLocations(saves, session, api, grants, open && foreground) { if (open) save(it) }
        }
        val saved = saves.confirmed(null)
        val locations = saved || WRITE_LIKES !in grants
        SaveActions(
            button = PlayerAction(
                icon = if (saved) Icons.Filled.CheckCircle else Icons.Filled.AddCircleOutline,
                label = if (locations) "保存位置" else "添加到已点赞的歌曲",
                enabled = foreground && saves.current() && saves.pending == null,
                accent = saved
            ) { if (locations) show() else save(null) },
            openLocations = ::show
        )
    }
}

@Composable
private fun SaveLocations(
    saves: TrackSaves, session: SpotifySession, api: SpotifyPlaybackClient, grants: Set<String>,
    active: Boolean, onSave: (SpotifyLibraryPlaylist?) -> Unit
) {
    val column = rememberBrowseColumn()
    val canLike = WRITE_LIKES in grants
    val canList = SpotifyLibraryQuery().requiredScope in grants
    // Reuse pagination only, never the home shelf's account, entries or alternate client.
    val shelf = remember(saves, canList) { HomePlaylistShelf(saves.account, null, canList) }
    val library = remember(api) { SpotifyLibraryClient(api = api) }
    val query = shelf.requested
    LaunchedEffect(active, shelf, query) {
        if (!active || !saves.current() || query == null) return@LaunchedEffect
        val result = library.load(session, query)
        currentCoroutineContext().ensureActive()
        if (saves.current()) shelf.complete(query, result)
    }
    ScreenScaffold(scrollState = column.state, timeText = {}) {
        ScalingLazyColumn(column) {
            item { BrowseHeading("保存位置") }
            item { SaveLocationChip(null, saves, active && canLike) { onSave(null) } }
            if (!canLike) item { MessageMediaDisplay(message = "未授权写入已点赞的歌曲") }
            if (READ_LIKES !in grants) item { MessageMediaDisplay(message = "未授权读取点赞状态") }
            else saves.readError?.let { error -> item { MessageMediaDisplay(message = error) } }
            if (shelf.playlists.isNotEmpty()) {
                val canAdd = shelf.playlists.any { it.writeScope(grants) != null }
                item { MessageMediaDisplay(message = if (canAdd) "歌单仅标记本次添加" else "暂无可写入的歌单") }
            }
            items(count = shelf.playlists.size, key = { shelf.playlists[it].id }) { index ->
                val playlist = shelf.playlists[index]
                val visible by remember(column, playlist.id) {
                    derivedStateOf { column.state.layoutInfo.visibleItemsInfo.any { it.key == playlist.id } }
                }
                SaveLocationChip(playlist, saves, active && playlist.writeScope(grants) != null, active && visible) {
                    onSave(playlist)
                }
            }
            val message = when {
                !canList -> "未授权读取歌单"
                query != null -> "正在加载歌单…"
                shelf.error != null -> shelf.error
                shelf.playlists.isEmpty() -> "暂无可显示的歌单"
                else -> null
            }
            if (message != null) item { MessageMediaDisplay(message = message) }
            if (query == null && shelf.next != null) {
                item {
                    Chip(if (shelf.error == null) "更多歌单" else "重试", shelf::requestNext,
                        icon = Icons.Filled.ExpandMore.asPaintable(), enabled = active, colors = browseColors())
                }
            }
        }
    }
}

@Composable
private fun SaveLocationChip(
    playlist: SpotifyLibraryPlaylist?, saves: TrackSaves, writable: Boolean,
    loadCover: Boolean = false, onClick: () -> Unit
) {
    val saved = saves.confirmed(playlist)
    val busy = saves.pending == (playlist?.id ?: LikedSongs.webUrl)
    val cover = rememberSpotifyArtwork(playlist?.coverUrl.takeIf { loadCover })
    val square = Modifier.size(36.dp).clip(RoundedCornerShape(4.dp))
    Chip(
        onClick = onClick, enabled = writable && !saved && saves.pending == null,
        modifier = Modifier.fillMaxWidth().height(52.dp), colors = browseColors(),
        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
        icon = {
            when {
                playlist == null -> Icon(Icons.Filled.Favorite.asPaintable(), null,
                    square.background(likedGradient).padding(9.dp), tint = Color.White)
                cover != null -> key(cover) { MediaArtwork(cover.asPaintable(), null, square) }
                else -> Icon(Icons.AutoMirrored.Filled.QueueMusic.asPaintable(), null,
                    square.padding(5.dp), tint = SpotfurryColors.TextSecondary)
            }
        },
        label = {
            val center = Modifier.align(Alignment.CenterVertically)
            Text(playlist?.name ?: "已点赞的歌曲", modifier = center.weight(1f), color = Color.White,
                maxLines = 2, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleSmall)
            val icon = when {
                saved -> Icons.Filled.CheckCircle
                busy -> Icons.Filled.HourglassTop
                else -> Icons.Filled.AddCircleOutline
            }
            Icon(icon.asPaintable(), when { saved -> "已保存"; busy -> "保存中"; writable -> "添加"; else -> "只读" },
                center.size(22.dp), tint = when {
                    saved -> SpotfurryColors.Emerald
                    writable && saves.pending == null -> Color.White
                    else -> SpotfurryColors.TextSecondary
                })
        }
    )
}

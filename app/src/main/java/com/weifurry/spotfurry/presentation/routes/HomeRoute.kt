@file:OptIn(com.google.android.horologist.annotations.ExperimentalHorologistApi::class)

package com.weifurry.spotfurry.presentation.routes

import android.app.Activity
import android.app.RemoteInput
import android.content.ActivityNotFoundException
import android.widget.Toast
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import androidx.wear.compose.foundation.lazy.ScalingLazyListScope
import androidx.wear.compose.foundation.lazy.ScalingLazyListState
import androidx.wear.compose.material.ChipDefaults
import androidx.wear.compose.material3.Dialog
import androidx.wear.compose.material3.IconButtonDefaults
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.material3.ScreenScaffold
import androidx.wear.compose.material3.Text
import androidx.wear.input.RemoteInputIntentHelper
import com.google.android.horologist.compose.layout.ScalingLazyColumn
import com.google.android.horologist.compose.material.Chip
import com.google.android.horologist.compose.material.Icon
import com.google.android.horologist.compose.material.ResponsiveListHeader
import com.google.android.horologist.images.base.paintable.BitmapPaintable.Companion.asPaintable
import com.google.android.horologist.images.base.paintable.ImageVectorPaintable.Companion.asPaintable
import com.google.android.horologist.media.ui.material3.components.MediaArtwork
import com.google.android.horologist.media.ui.material3.components.controls.MediaButton
import com.google.android.horologist.media.ui.material3.components.display.MessageMediaDisplay
import com.weifurry.spotfurry.data.spotify.SpotifyLibraryClient
import com.weifurry.spotfurry.data.spotify.SpotifyLibraryPlaylist
import com.weifurry.spotfurry.data.spotify.SpotifyLibrarySource
import com.weifurry.spotfurry.data.spotify.SpotifySession
import com.weifurry.spotfurry.playplay.PlayPlayStateBus
import com.weifurry.spotfurry.playplay.PlayPlayToggleSnapshot
import com.weifurry.spotfurry.presentation.components.HomePlaylistShelf
import com.weifurry.spotfurry.presentation.components.HomePlaylistStore
import com.weifurry.spotfurry.presentation.components.rememberSpotifyArtwork
import com.weifurry.spotfurry.presentation.theme.SpotfurryColors
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

private const val SEARCH = "playlist-filter"
internal val likedGradient = Brush.linearGradient(listOf(Color(0xFF450AF5), Color(0xFF8E88DC), Color(0xFFC4EFD9)))
private val artworkSize = Modifier.size(40.dp).clip(RoundedCornerShape(4.dp))
internal val PlayPlayToggleSnapshot.libraryRevision get() = revision.takeIf { enabled && authorized }

@Composable
internal fun HomeRoute(
    session: SpotifySession,
    client: SpotifyLibraryClient,
    onLibrary: () -> Unit,
    onSettings: () -> Unit,
    onPlayer: () -> Unit,
    onOpen: (SpotifyLibrarySource) -> Unit,
    playingTitle: String?,
    visible: Boolean
) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val lifecycleState by lifecycle.currentStateFlow.collectAsState()
    val account = session.accountChanges.collectAsStateWithLifecycle().value
    val desktop = PlayPlayStateBus.flow.collectAsStateWithLifecycle().value.libraryRevision
    val available = desktop != null || session.hasSession()
    val owner = LocalActivity.current as? ViewModelStoreOwner
    val store = remember(owner) {
        if (owner == null) HomePlaylistStore() else ViewModelProvider(owner)[HomePlaylistStore::class.java]
    }
    val shelf = remember(store, account, desktop, available) { store.forSource(account, desktop, available) }
    var searching by remember(shelf) { mutableStateOf(false) }
    val foreground = visible && lifecycleState.isAtLeast(Lifecycle.State.RESUMED)
    val pageVisible by rememberUpdatedState(visible)
    fun current() = pageVisible && lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) &&
        account == session.accountGeneration() && desktop == PlayPlayStateBus.flow.value.libraryRevision

    // Off-screen composition is not consent to load. A cancelled request remains
    // pending; returning to a completed page must not fetch it or its successor.
    val requested = shelf.requested
    LaunchedEffect(visible, lifecycle, session, client, shelf, requested) {
        if (!visible || requested == null) return@LaunchedEffect
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            if (!current() || shelf.requested != requested) return@repeatOnLifecycle
            val result = client.load(session, requested)
            currentCoroutineContext().ensureActive()
            if (current()) shelf.complete(requested, result)
        }
    }

    val column = rememberBrowseColumn()
    // Leave the page indicator and unconsumed scroll at the top to VerticalPagerScreen.
    ScreenScaffold(scrollState = column.state, timeText = {}, scrollIndicator = {}) {
        ScalingLazyColumn(column) {
            item(key = "home") { Icon(Icons.Filled.Home.asPaintable(), "主页", Modifier.size(20.dp), tint = Color.White) }
            item(key = "actions") { HomeActions(onSearch = { searching = true }, onLibrary = onLibrary) }
            item(key = "liked") { LikedSongsChip { if (current()) onOpen(SpotifyLibrarySource.LikedSongs) } }
            if (!playingTitle.isNullOrBlank()) {
                item(key = "playing") {
                    Chip(playingTitle, onPlayer, icon = Icons.Filled.GraphicEq.asPaintable(), colors = browseColors(true))
                }
            }
            item(key = "heading") { BrowseHeading("你的歌单") }
            playlistRows(shelf.playlists, column.state, foreground && !searching, showDetails = false) {
                if (current()) onOpen(it)
            }
            when {
                !available -> item {
                    Chip("登录 Spotify", onSettings, icon = Icons.Filled.AccountCircle.asPaintable(), colors = browseColors())
                }
                requested != null -> item { MessageMediaDisplay(message = "正在加载歌单…") }
                shelf.error != null -> item {
                    Chip("重试", shelf::requestNext, secondaryLabel = shelf.error,
                        icon = Icons.Filled.Refresh.asPaintable(), colors = browseColors())
                }
                shelf.next != null -> item {
                    Chip("加载更多歌单", shelf::requestNext, icon = Icons.Filled.ExpandMore.asPaintable(), colors = browseColors())
                }
                shelf.playlists.isEmpty() -> item { MessageMediaDisplay(message = "暂无歌单") }
            }
            item(key = "settings") { BrowseSettingsButton(onSettings) }
        }
    }

    key(shelf) {
        PlaylistSearchDialog(
            open = searching && visible, foreground = foreground, shelf = shelf,
            onDismiss = { searching = false },
            onOpen = { if (current()) onOpen(it) }
        )
    }
}

@Composable
private fun HomeActions(onSearch: () -> Unit, onLibrary: () -> Unit) {
    val buttons = IconButtonDefaults.filledIconButtonColors(
        containerColor = SpotfurryColors.SurfaceElevated, contentColor = Color.White
    )
    Row(Modifier.fillMaxWidth(.74f), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        val button = Modifier.weight(1f).height(48.dp)
        MediaButton(
            onSearch, Icons.Filled.Search, "搜索", button,
            buttonPadding = PaddingValues(vertical = 4.dp), iconSize = 26.dp, colors = buttons, shape = CircleShape
        )
        MediaButton(
            onLibrary, Icons.Filled.LibraryMusic, "音乐库", button,
            buttonPadding = PaddingValues(vertical = 4.dp), iconSize = 25.dp, colors = buttons, shape = CircleShape
        )
    }
}

@Composable
internal fun LikedSongsChip(onOpen: () -> Unit) {
    Chip(
        label = "已点赞的歌曲", onClick = onOpen, colors = browseColors(), largeIcon = true,
        icon = {
            Icon(Icons.Filled.Favorite.asPaintable(), null, artworkSize.background(likedGradient).padding(10.dp), tint = Color.White)
        }
    )
}

private fun ScalingLazyListScope.playlistRows(
    playlists: List<SpotifyLibraryPlaylist>,
    list: ScalingLazyListState,
    foreground: Boolean,
    showDetails: Boolean,
    onOpen: (SpotifyLibraryPlaylist) -> Unit
) {
    items(count = playlists.size, key = { playlists[it].id }) { index ->
        val playlist = playlists[index]
        // Lazy precomposition outside the viewport must not start a cover request.
        val inView by remember(list, playlist.id) {
            derivedStateOf { list.layoutInfo.visibleItemsInfo.any { it.key == playlist.id } }
        }
        val bitmap = rememberSpotifyArtwork(playlist.coverUrl.takeIf { foreground && inView })
        Chip(
            label = playlist.name, onClick = { onOpen(playlist) }, colors = browseColors(), largeIcon = true,
            secondaryLabel = if (showDetails) playlist.itemCount?.let { "歌单 · $it 首" } ?: "歌单" else null,
            icon = {
                if (bitmap != null) {
                    key(bitmap) { MediaArtwork(bitmap.asPaintable(), null, artworkSize) }
                } else {
                    Icon(Icons.Filled.Album.asPaintable(), null,
                        artworkSize.background(SpotfurryColors.SurfaceElevated).padding(8.dp))
                }
            }
        )
    }
}

@Composable
private fun PlaylistSearchDialog(
    open: Boolean,
    foreground: Boolean,
    shelf: HomePlaylistShelf,
    onDismiss: () -> Unit,
    onOpen: (SpotifyLibraryPlaylist) -> Unit
) {
    val context = LocalContext.current
    var filter by remember { mutableStateOf("") }
    val input = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            result.data?.let(RemoteInput::getResultsFromIntent)?.getCharSequence(SEARCH)?.let {
                filter = it.toString().trim().take(80)
            }
        }
    }
    fun dismiss() {
        filter = ""
        onDismiss()
    }
    fun requestText() {
        val intent = RemoteInputIntentHelper.createActionRemoteInputIntent()
        val field = RemoteInput.Builder(SEARCH).setLabel("搜索已加载的歌单").build()
        RemoteInputIntentHelper.putRemoteInputsExtra(intent, listOf(field))
        try {
            input.launch(intent)
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(context, "手表不支持文字输入", Toast.LENGTH_SHORT).show()
        }
    }
    Dialog(open, ::dismiss) {
        val column = rememberBrowseColumn()
        val matches = remember(shelf.playlists, filter) { shelf.search(filter) }
        ScreenScaffold(scrollState = column.state, timeText = {}) {
            ScalingLazyColumn(column) {
                item(key = "magnifier") { Icon(Icons.Filled.Search.asPaintable(), "搜索", Modifier.size(22.dp), tint = Color.White) }
                item(key = "input") {
                    Chip(
                        label = filter.ifEmpty { "搜索" }, onClick = ::requestText, modifier = Modifier.fillMaxWidth(.75f),
                        colors = ChipDefaults.chipColors(backgroundColor = SpotfurryColors.SurfaceElevated, contentColor = Color.White)
                    )
                }
                item(key = "scope") {
                    ResponsiveListHeader(contentPadding = PaddingValues(vertical = 4.dp)) {
                        Text("仅搜索已加载的歌单", Modifier.fillMaxWidth(), textAlign = TextAlign.Center,
                            style = MaterialTheme.typography.bodyMedium, color = SpotfurryColors.TextSecondary)
                    }
                }
                playlistRows(matches, column.state, open && foreground, showDetails = true) {
                    dismiss()
                    onOpen(it)
                }
                if (matches.isEmpty()) {
                    item {
                        MessageMediaDisplay(message = when {
                            !shelf.available -> "请先登录 Spotify"
                            shelf.requested != null -> "正在加载歌单…"
                            shelf.error != null && shelf.playlists.isEmpty() -> "加载失败，请回主页重试"
                            shelf.playlists.isEmpty() -> "暂无歌单"
                            else -> "没有匹配的歌单"
                        })
                    }
                }
                if (filter.isNotEmpty()) {
                    item { Chip("清除搜索", { filter = "" }, icon = Icons.Filled.Close.asPaintable(), colors = browseColors()) }
                }
                if (shelf.next != null || !shelf.available) {
                    item { Chip("返回主页", ::dismiss, colors = browseColors()) }
                }
            }
        }
    }
}

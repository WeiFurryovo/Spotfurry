@file:OptIn(com.google.android.horologist.annotations.ExperimentalHorologistApi::class)

package com.weifurry.spotfurry.presentation.routes

import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import androidx.wear.compose.foundation.lazy.ScalingLazyListScope
import androidx.wear.compose.foundation.lazy.ScalingLazyListState
import androidx.wear.compose.material3.IconButtonDefaults
import androidx.wear.compose.material3.ScreenScaffold
import androidx.wear.compose.material3.Text
import com.google.android.horologist.compose.layout.ScalingLazyColumn
import com.google.android.horologist.compose.material.Chip
import com.google.android.horologist.compose.material.Icon
import com.google.android.horologist.images.base.paintable.BitmapPaintable.Companion.asPaintable
import com.google.android.horologist.images.base.paintable.ImageVectorPaintable.Companion.asPaintable
import com.google.android.horologist.media.ui.material3.components.MediaArtwork
import com.google.android.horologist.media.ui.material3.components.controls.MediaButton
import com.google.android.horologist.media.ui.material3.components.display.MessageMediaDisplay
import com.weifurry.spotfurry.data.spotify.SpotifyLibraryClient
import com.weifurry.spotfurry.data.spotify.SpotifyLibraryPlaylist
import com.weifurry.spotfurry.data.spotify.SpotifyLibraryQuery
import com.weifurry.spotfurry.data.spotify.SpotifyLibrarySource
import com.weifurry.spotfurry.data.spotify.SpotifySession
import com.weifurry.spotfurry.playplay.PlayPlayStateBus
import com.weifurry.spotfurry.playplay.libraryRevision
import com.weifurry.spotfurry.presentation.components.HomePlaylistShelf
import com.weifurry.spotfurry.presentation.components.HomePlaylistStore
import com.weifurry.spotfurry.presentation.components.rememberSpotifyArtwork
import com.weifurry.spotfurry.presentation.theme.SpotfurryColors
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal val likedGradient = Brush.linearGradient(listOf(Color(0xFF450AF5), Color(0xFF8E88DC), Color(0xFFC4EFD9)))
private val artworkSize = Modifier.size(48.dp).clip(RoundedCornerShape(4.dp))

// Home and the full-screen search entry share one source-bound shelf. Only the visible
// screen may finish a requested page; filtering never fetches a successor.
@Composable
internal fun rememberPlaylistShelf(
    session: SpotifySession, client: SpotifyLibraryClient, visible: Boolean
): HomePlaylistShelf {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val account = session.accountChanges.collectAsStateWithLifecycle().value
    val desktop = PlayPlayStateBus.flow.collectAsStateWithLifecycle().value.libraryRevision
    val available = desktop != null || session.hasSession()
    val owner = LocalActivity.current as? ViewModelStoreOwner
    val store = remember(owner) {
        if (owner == null) HomePlaylistStore() else ViewModelProvider(owner)[HomePlaylistStore::class.java]
    }
    val shelf = remember(store, account, desktop, available) { store.forSource(account, desktop, available) }
    val pageVisible by rememberUpdatedState(visible)
    fun current() = pageVisible && lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) &&
        account == session.accountGeneration() && desktop == PlayPlayStateBus.flow.value.libraryRevision
    val pending = shelf.pending
    LaunchedEffect(visible, lifecycle, session, client, shelf, pending) {
        if (!visible || pending == null) return@LaunchedEffect
        val requested = pending.query
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            if (!current() || shelf.pending !== pending) return@repeatOnLifecycle
            val result = client.load(session, requested, ::current)
            currentCoroutineContext().ensureActive()
            if (current()) shelf.complete(requested, result)
        }
    }
    return shelf
}

@Composable
internal fun HomeRoute(
    session: SpotifySession,
    client: SpotifyLibraryClient,
    onSearch: (SearchSource) -> Unit,
    onLibrary: () -> Unit,
    onSettings: () -> Unit,
    onPlayer: () -> Unit,
    onOpen: (SpotifyLibraryQuery) -> Unit,
    playingSourceKey: String?,
    visible: Boolean
) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val lifecycleState by lifecycle.currentStateFlow.collectAsState()
    val shelf = rememberPlaylistShelf(session, client, visible)
    val albums = rememberAlbumPreview(session, client, visible)
    val foreground = visible && lifecycleState.isAtLeast(Lifecycle.State.RESUMED)
    val pageVisible by rememberUpdatedState(visible)
    fun current() = pageVisible && lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) &&
        shelf.account == session.accountGeneration() && shelf.desktopRevision == PlayPlayStateBus.flow.value.libraryRevision

    val column = rememberBrowseColumn()
    val savedAlbums = albums.model.preview
    val albumPage = albums.model.page
    val showPlaylistsSection = !shelf.available || shelf.playlists.isNotEmpty() || shelf.requested != null || shelf.error != null
    // Leave the page indicator and unconsumed scroll at the top to VerticalPagerScreen.
    ScreenScaffold(scrollState = column.state, timeText = {}, scrollIndicator = {}) {
        ScalingLazyColumn(column, Modifier.background(SpotfurryColors.OledBlack)) {
            item(key = "home") { Icon(Icons.Filled.Home.asPaintable(), "主页", Modifier.size(18.dp), tint = Color.White) }
            item(key = "actions") { HomeActions(onSearch = { onSearch(SearchSource.CATALOG) }, onLibrary = onLibrary) }
            item(key = "liked") {
                val likedActive = playingSourceKey == SpotifyLibrarySource.LikedSongs.webUrl
                LikedSongsChip(active = likedActive) {
                    if (current()) onOpen(SpotifyLibraryQuery(SpotifyLibrarySource.LikedSongs, binding = shelf.binding))
                }
            }
            items(count = savedAlbums.size, key = { "home-album-${savedAlbums[it].id}" }) { index ->
                val album = savedAlbums[index]
                val rowKey = "home-album-${album.id}"
                val inView by remember(column.state, rowKey) {
                    derivedStateOf { column.state.layoutInfo.visibleItemsInfo.any { it.key == rowKey } }
                }
                val bitmap = rememberSpotifyArtwork(album.coverUrl.takeIf { foreground && inView })
                val active = playingSourceKey != null && playingSourceKey == album.webUrl
                Chip(
                    label = album.name,
                    onClick = {
                        if (albums.current() && albums.model.page === albumPage) {
                            onOpen(SpotifyLibraryQuery(album, binding = albumPage?.binding))
                        }
                    },
                    colors = browseColors(active),
                    largeIcon = true,
                    icon = {
                        if (bitmap != null) {
                            key(bitmap) { MediaArtwork(bitmap.asPaintable(), null, artworkSize) }
                        } else {
                            Icon(
                                Icons.Filled.Album.asPaintable(), null,
                                artworkSize.background(SpotfurryColors.PillDark).padding(12.dp),
                                tint = SpotfurryColors.TextSecondary
                            )
                        }
                    }
                )
            }
            if (showPlaylistsSection) {
                item(key = "heading") { BrowseHeading("你的歌单") }
                playlistRows(shelf.playlists, column.state, foreground, showDetails = false, playingSourceKey = playingSourceKey) {
                    if (current()) onOpen(SpotifyLibraryQuery(it, binding = shelf.binding))
                }
                when {
                    !shelf.available -> item(key = "login") {
                        Chip("登录 Spotify", onSettings, icon = Icons.Filled.AccountCircle.asPaintable(), colors = browseColors())
                    }
                    shelf.requested != null -> item(key = "loading") { MessageMediaDisplay(message = "正在加载歌单…") }
                    shelf.error != null -> item(key = "retry") {
                        Chip("重试", shelf::requestNext, secondaryLabel = shelf.error,
                            icon = Icons.Filled.Refresh.asPaintable(), colors = browseColors())
                    }
                    shelf.next != null -> item(key = "more") {
                        Chip("加载更多歌单", shelf::requestNext, icon = Icons.Filled.ExpandMore.asPaintable(), colors = browseColors())
                    }
                }
            }
            item(key = "settings") {
                Box(Modifier.padding(top = 10.dp)) {
                    BrowseSettingsButton(onSettings)
                }
            }
        }
    }
}

internal fun ScalingLazyListScope.playlistRefresh(shelf: HomePlaylistShelf, current: () -> Boolean) {
    if (!shelf.available || shelf.requested != null || shelf.error != null) return
    if (shelf.limited) item(key = "scan-limit") {
        MessageMediaDisplay(message = "只显示部分歌单 · 已达扫描上限")
    }
    item(key = "refresh-playlists") {
        Chip("刷新歌单", { if (current()) shelf.refresh() },
            icon = Icons.Filled.Refresh.asPaintable(), colors = browseColors())
    }
}

@Composable
private fun HomeActions(onSearch: () -> Unit, onLibrary: () -> Unit) {
    Row(
        Modifier.fillMaxWidth(.78f).padding(top = 2.dp, bottom = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        HomePillAction("搜索", Icons.Filled.Search, onSearch, Modifier.weight(1f))
        HomePillAction("音乐库", Icons.Filled.LibraryMusic, onLibrary, Modifier.weight(1f))
    }
}

@Composable
private fun HomePillAction(
    label: String,
    icon: ImageVector,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val colors = IconButtonDefaults.filledIconButtonColors(
        containerColor = SpotfurryColors.PillDark, contentColor = SpotfurryColors.TextSecondary
    )
    Column(
        modifier = modifier.clickable(
            interactionSource = remember { MutableInteractionSource() },
            indication = null,
            role = Role.Button,
            onClick = onClick
        ),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        MediaButton(
            onClick = onClick, icon = icon, contentDescription = label,
            modifier = Modifier.fillMaxWidth().height(42.dp),
            buttonPadding = PaddingValues(vertical = 2.dp), iconSize = 22.dp,
            colors = colors, shape = CircleShape
        )
        Text(
            text = label,
            color = SpotfurryColors.TextSecondary,
            fontSize = 11.sp,
            textAlign = TextAlign.Center,
            maxLines = 1
        )
    }
}

@Composable
internal fun LikedSongsChip(active: Boolean = false, onOpen: () -> Unit) {
    Chip(
        label = "已点赞的歌曲", onClick = onOpen, colors = browseColors(active), largeIcon = true,
        icon = {
            Icon(Icons.Filled.Favorite.asPaintable(), null, artworkSize.background(likedGradient).padding(12.dp), tint = Color.White)
        }
    )
}

internal fun ScalingLazyListScope.playlistRows(
    playlists: List<SpotifyLibraryPlaylist>,
    list: ScalingLazyListState,
    foreground: Boolean,
    showDetails: Boolean,
    playingSourceKey: String? = null,
    onOpen: (SpotifyLibraryPlaylist) -> Unit
) {
    items(count = playlists.size, key = { playlists[it].id }) { index ->
        val playlist = playlists[index]
        // Lazy precomposition outside the viewport must not start a cover request.
        val inView by remember(list, playlist.id) {
            derivedStateOf { list.layoutInfo.visibleItemsInfo.any { it.key == playlist.id } }
        }
        val bitmap = rememberSpotifyArtwork(playlist.coverUrl.takeIf { foreground && inView })
        val active = playingSourceKey != null && playingSourceKey == playlist.webUrl
        Chip(
            label = playlist.name, onClick = { onOpen(playlist) }, colors = browseColors(active), largeIcon = true,
            secondaryLabel = if (showDetails) playlist.itemCount?.let { "歌单 · $it 首" } ?: "歌单" else null,
            icon = {
                if (bitmap != null) {
                    key(bitmap) { MediaArtwork(bitmap.asPaintable(), null, artworkSize) }
                } else {
                    Icon(Icons.Filled.MusicNote.asPaintable(), null,
                        artworkSize.background(SpotfurryColors.PillDark).padding(12.dp),
                        tint = SpotfurryColors.TextSecondary)
                }
            }
        )
    }
}

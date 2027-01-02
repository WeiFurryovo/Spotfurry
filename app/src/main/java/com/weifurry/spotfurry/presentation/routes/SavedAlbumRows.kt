@file:OptIn(com.google.android.horologist.annotations.ExperimentalHorologistApi::class)

package com.weifurry.spotfurry.presentation.routes

import android.os.SystemClock
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Album
import androidx.compose.material.icons.filled.Search
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import androidx.wear.compose.foundation.lazy.ScalingLazyListScope
import androidx.wear.compose.foundation.lazy.ScalingLazyListState
import com.google.android.horologist.compose.material.Chip
import com.google.android.horologist.compose.material.Icon
import com.google.android.horologist.images.base.paintable.BitmapPaintable.Companion.asPaintable
import com.google.android.horologist.images.base.paintable.ImageVectorPaintable.Companion.asPaintable
import com.google.android.horologist.media.ui.material3.components.MediaArtwork
import com.weifurry.spotfurry.data.spotify.SpotifyLibraryAlbum
import com.weifurry.spotfurry.data.spotify.SpotifyLibraryClient
import com.weifurry.spotfurry.data.spotify.SpotifyLibraryQuery
import com.weifurry.spotfurry.data.spotify.SpotifyLibrarySource.SavedAlbums
import com.weifurry.spotfurry.data.spotify.SpotifySession
import com.weifurry.spotfurry.playplay.PlayPlayStateBus
import com.weifurry.spotfurry.playplay.libraryRevision
import com.weifurry.spotfurry.presentation.components.AlbumAccess
import com.weifurry.spotfurry.presentation.components.SavedAlbumPreview
import com.weifurry.spotfurry.presentation.components.SavedAlbumStore
import com.weifurry.spotfurry.presentation.components.albumAccess
import com.weifurry.spotfurry.presentation.components.rememberSpotifyArtwork
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal class AlbumPreviewUi(val model: SavedAlbumPreview, val current: () -> Boolean)

@Composable
internal fun rememberAlbumPreview(session: SpotifySession, client: SpotifyLibraryClient, visible: Boolean): AlbumPreviewUi {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val owner = LocalActivity.current as? ViewModelStoreOwner
    val store = remember(owner) {
        if (owner == null) SavedAlbumStore() else ViewModelProvider(owner)[SavedAlbumStore::class.java]
    }
    val account = session.accountChanges.collectAsStateWithLifecycle().value
    val playPlayRevision = PlayPlayStateBus.flow.collectAsStateWithLifecycle().value.libraryRevision
    fun access() = albumAccess(session.hasSession(), session.grantedScopes(), PlayPlayStateBus.flow.value.libraryRevision != null)
    val permission = access()
    val model = remember(store, account, playPlayRevision, permission) {
        store.forAccount(account, permission, playPlayRevision)
    }
    val active by rememberUpdatedState(visible)
    fun current() = active && lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) &&
        account == session.accountGeneration() &&
        playPlayRevision == PlayPlayStateBus.flow.value.libraryRevision &&
        permission == access()

    val pending = model.pending
    LaunchedEffect(lifecycle, client, session, model, visible, pending) {
        if (!visible || permission != AlbumAccess.READ) return@LaunchedEffect
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            if (!current()) return@repeatOnLifecycle
            if (pending == null) {
                model.refreshIfStale(SystemClock.elapsedRealtime())
            } else if (pending === model.pending) {
                val result = client.load(session, client.bind(session, pending))
                currentCoroutineContext().ensureActive()
                if (current()) model.complete(pending, result, SystemClock.elapsedRealtime())
            }
        }
    }
    return AlbumPreviewUi(model, ::current)
}

internal fun ScalingLazyListScope.albumPreviewRows(
    ui: AlbumPreviewUi,
    list: ScalingLazyListState,
    visible: Boolean,
    onAccount: () -> Unit,
    onSearch: (SearchSource) -> Unit,
    onOpen: (SpotifyLibraryQuery) -> Unit
) {
    val model = ui.model
    val page = model.page
    val rows = model.preview
    val subtitle = when {
        model.error != null -> model.error
        model.pending != null -> "正在加载专辑…"
        page?.emptyFirstPage == true -> "尚未收藏 · 点此刷新"
        page?.entries?.isEmpty() == true -> "本页暂无专辑 · 点此刷新"
        rows.isEmpty() -> "本页专辑不可用"
        page?.total != null -> "查看全部 · ${page.total} 张"
        else -> "查看全部专辑"
    }
    item(key = "saved-albums") {
        Chip("已收藏的专辑", {
            if (ui.current()) {
                if (model.access != AlbumAccess.READ) onAccount() else {
                    if (model.error == null && model.page?.entries?.isEmpty() == true) model.refresh()
                    onOpen(SpotifyLibraryQuery(SavedAlbums, binding = model.page?.binding))
                }
            }
        }, secondaryLabel = subtitle, icon = Icons.Filled.Album.asPaintable(), colors = browseColors())
    }
    if (model.offerCatalogSearch) item(key = "search-albums") {
        Chip("搜索专辑", {
            if (ui.current() && model.offerCatalogSearch) onSearch(SearchSource.ALBUM)
        }, secondaryLabel = "公开目录 · 非个人收藏", icon = Icons.Filled.Search.asPaintable(), colors = browseColors())
    }
    items(count = rows.size, key = { "album-${rows[it].id}" }) { index ->
        val album = rows[index]
        AlbumRow(album, list, "album-${album.id}", visible) {
            if (ui.current() && model.page === page) onOpen(SpotifyLibraryQuery(album, binding = page?.binding))
        }
    }
}

@Composable
internal fun AlbumRow(
    album: SpotifyLibraryAlbum, list: ScalingLazyListState, rowKey: String, visible: Boolean, onOpen: () -> Unit
) {
    val inView by remember(list, rowKey) {
        derivedStateOf { list.layoutInfo.visibleItemsInfo.any { it.key == rowKey } }
    }
    val image = rememberSpotifyArtwork(album.coverUrl.takeIf { visible && inView })
    val details = album.artists.ifBlank { album.itemCount?.let { "$it 首" } ?: "专辑" }
    Chip(album.name, onOpen, secondaryLabel = details, colors = browseColors(), largeIcon = true,
        icon = {
            val square = Modifier.size(48.dp).clip(RoundedCornerShape(4.dp))
            if (image != null) key(image) { MediaArtwork(image.asPaintable(), null, square) }
            else Icon(Icons.Filled.Album.asPaintable(), null, square)
        })
}

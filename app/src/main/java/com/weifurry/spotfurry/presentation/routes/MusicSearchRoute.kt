@file:OptIn(com.google.android.horologist.annotations.ExperimentalHorologistApi::class)

package com.weifurry.spotfurry.presentation.routes

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowLeft
import androidx.compose.material.icons.filled.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.material3.ScreenScaffold
import androidx.wear.compose.material3.Text
import com.google.android.horologist.compose.layout.ScalingLazyColumn
import com.google.android.horologist.compose.layout.ScalingLazyColumnState
import com.google.android.horologist.compose.material.Chip
import com.google.android.horologist.compose.material.Icon
import com.google.android.horologist.images.base.paintable.ImageVectorPaintable.Companion.asPaintable
import com.google.android.horologist.media.ui.material3.components.display.MessageMediaDisplay
import com.weifurry.spotfurry.data.spotify.SEARCH_LIMIT
import com.weifurry.spotfurry.data.spotify.SpotifyLibraryClient
import com.weifurry.spotfurry.data.spotify.SpotifyLibraryQuery
import com.weifurry.spotfurry.data.spotify.SpotifyLibrarySource
import com.weifurry.spotfurry.data.spotify.SpotifyPlaybackClient
import com.weifurry.spotfurry.data.spotify.SpotifySession
import com.weifurry.spotfurry.data.spotify.SpotifySessionException
import com.weifurry.spotfurry.playback.WatchQueuePage
import com.weifurry.spotfurry.playback.WatchQueueSeed
import com.weifurry.spotfurry.presentation.components.SpotifyAttribution
import com.weifurry.spotfurry.presentation.theme.SpotfurryColors

/** One full-screen list. No dialog over the pager, external input activity or result Intent. */
@Composable
internal fun MusicSearchRoute(
    state: MusicSearchState,
    column: ScalingLazyColumnState,
    session: SpotifySession,
    library: SpotifyLibraryClient,
    api: SpotifyPlaybackClient,
    visible: Boolean,
    current: () -> Boolean,
    playingUrl: String?,
    playingSlot: Pair<String, Int>?,
    onSong: (WatchQueueSeed) -> Unit,
    onCollection: (SpotifyLibrarySource) -> Unit,
    onAccount: () -> Unit,
    onBack: () -> Unit
) {
    val shelf = rememberPlaylistShelf(session, library, visible)
    val focus = LocalFocusManager.current
    val web = session.hasSession()
    val term = state.text.trim()
    val matches = remember(shelf.playlists, term) { shelf.search(term) }
    val window = state.window
    val page = window?.page
    val albums = window?.albumPage?.albums
    // Only songs form a queue. An album must first open its own track page.
    val queuePage = remember(window, page) {
        if (window == null || page == null) null
        else WatchQueuePage.search(window.term, window.source == SearchSource.LIKED, window.offset, page)
    }
    val error = window?.error
    val colors = browseColors()
    // A delayed callback must not follow the replacement account's guard.
    fun valid() = current() && state.window === window
    fun submit(source: SearchSource, offset: Int = 0) {
        if (!valid() || state.text.trim() != term) return
        focus.clearFocus()
        state.submit(source, offset)
    }

    // The result header can be below the fold on a round 227 dp watch. Move there once
    // for a new submission or page, but keep the exact position when returning from a song.
    LaunchedEffect(window, visible) {
        if (visible && window?.loading == true && valid()) {
            val header = 2 + (if (web) 1 else 0) + (if (shelf.available) 1 else 0)
            column.state.scrollToItem(header)
        }
    }

    // Changing the text just filters loaded playlist names. Only a deliberate submission
    // searches Spotify. A previous screen, account or request cannot publish here.
    LaunchedEffect(window, visible) {
        if (!visible || window == null || !window.loading) return@LaunchedEffect
        window.load(::valid) {
            when (window.source) {
                SearchSource.CATALOG, SearchSource.ALBUM -> session.authorized(requiredScope = "") { token ->
                    // Public catalog metadata needs no additional scope. Never reuse a local player login.
                    if (!valid()) Result.failure(SpotifySessionException("CHANGED"))
                    else if (window.source == SearchSource.ALBUM) api.searchAlbums(token, window.term, window.offset)
                    else api.searchTracks(token, window.term, window.offset)
                }
                SearchSource.LIKED -> library.load(session,
                    SpotifyLibraryQuery(SpotifyLibrarySource.LikedSongs, window.offset)
                ).map { it.matchLikedSongs(window.term) }
            }
        }
    }

    ScreenScaffold(scrollState = column.state, timeText = {}) {
        ScalingLazyColumn(column) {
            item(key = "heading") { BrowseHeading("搜索") }
            item(key = "input") {
                val placeholder = when {
                    web && state.catalogSource == SearchSource.ALBUM -> "专辑名或歌手"
                    web -> "歌名、歌手或歌单"
                    else -> "已点赞或歌单"
                }
                SearchField(state.text, placeholder, state::edit) {
                    // Some keyboards commit the last character and press Search in the
                    // same frame. Use the live text, not the previous composition's query.
                    if (current()) {
                        focus.clearFocus()
                        state.submitFromKeyboard(web, shelf.available)
                    }
                }
            }
            if (web) {
                item(key = "catalog") {
                    // Before input, choose the keyboard target. With text, submit it immediately.
                    Row(Modifier.fillMaxWidth(.92f), verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        SpotifyAttribution()
                        Chip("搜歌曲", { submit(SearchSource.CATALOG) }, modifier = Modifier.weight(1f),
                            colors = browseColors(state.catalogSource == SearchSource.CATALOG),
                            enabled = window?.loading != true || window.source != SearchSource.CATALOG)
                        Chip("搜专辑", { submit(SearchSource.ALBUM) }, modifier = Modifier.weight(1f),
                            colors = browseColors(state.catalogSource == SearchSource.ALBUM),
                            enabled = window?.loading != true || window.source != SearchSource.ALBUM)
                    }
                }
            }
            if (shelf.available) {
                item(key = "liked") {
                    if (term.isEmpty()) LikedSongsChip { onCollection(SpotifyLibrarySource.LikedSongs) }
                    else Chip("搜索已点赞", { submit(SearchSource.LIKED) },
                        secondaryLabel = "每次查 10 首", enabled = window?.loading != true,
                        icon = Icons.Filled.Favorite.asPaintable(), colors = colors)
                }
            }
            if (window != null) {
                item(key = "source") {
                    SearchNote("${window.source.title} · 第 ${window.offset / SEARCH_LIMIT + 1} 页")
                }
                when {
                    error != null -> {
                        item(key = "error") { SearchNote(error, true) }
                        item(key = "retry") {
                            Chip("重试搜索", { submit(window.source, window.offset) },
                                icon = Icons.Filled.Refresh.asPaintable(), colors = colors)
                        }
                    }
                    albums != null && albums.isEmpty() -> item(key = "empty") {
                        SearchNote(if (window.nextOffset != null || window.offset > 0) "本页没有匹配的专辑" else "没有匹配的专辑")
                    }
                    albums != null -> items(count = albums.size, key = { "result-album-${albums[it].id}" }) { index ->
                        val album = albums[index]
                        AlbumRow(album, column.state, "result-album-${album.id}", visible) {
                            if (valid()) onCollection(album)
                        }
                    }
                    page == null || queuePage == null -> item(key = "loading") { MessageMediaDisplay(message = "搜索中…") }
                    page.songs.isEmpty() -> item(key = "empty") {
                        SearchNote(if (page.nextOffset != null || window.offset > 0) "本页没有匹配的歌曲" else "没有匹配的歌曲")
                    }
                    else -> items(count = page.songs.size, key = { "song-$it" }) { index ->
                        val song = page.songs[index]
                        val active = queuePage.matchesPlayback(song, index, playingUrl, playingSlot)
                        Chip(song.name, { if (valid() && song.playable) queuePage.select(index)?.let(onSong) },
                            enabled = song.playable, colors = browseColors(active),
                            modifier = if (active) Modifier.semantics { stateDescription = "正在播放" } else Modifier,
                            secondaryLabel = if (song.playable) song.artists.ifBlank { "Spotify" } else "暂不可播放")
                    }
                }
                if (!window.loading && window.offset > 0) item(key = "prev") {
                    Chip("上一页", { submit(window.source, window.offset - SEARCH_LIMIT) }, colors = colors)
                }
                window.nextOffset?.let { next ->
                    item(key = "next") { Chip("下一页", { submit(window.source, next) }, colors = colors) }
                }
            }
            if (!web) item(key = "account") {
                Chip("登录 Spotify 账号", onAccount, secondaryLabel = "用于在线搜歌",
                    icon = Icons.Filled.AccountCircle.asPaintable(), colors = colors)
            }
            if (state.text.isNotEmpty()) item(key = "clear") {
                Chip("清除搜索", { state.edit("") }, icon = Icons.Filled.Close.asPaintable(), colors = colors)
            }
            if (shelf.available) {
                item(key = "playlists") { SearchNote("已加载的歌单 · ${matches.size}") }
                playlistRows(matches, column.state, visible, showDetails = true) {
                    if (valid() && term == state.text.trim()) onCollection(it)
                }
                when {
                    shelf.requested != null -> item { SearchNote("正在加载歌单…") }
                    shelf.error != null -> item {
                        Chip("重试加载歌单", shelf::requestNext, secondaryLabel = shelf.error, colors = colors)
                    }
                    shelf.next != null -> item { Chip("加载更多歌单", shelf::requestNext, colors = colors) }
                    matches.isEmpty() -> item { SearchNote(if (shelf.playlists.isEmpty()) shelf.emptyLabel else "没有匹配的歌单") }
                }
                playlistRefresh(shelf, ::valid)
            }
            item(key = "back") {
                Chip("返回", onBack, colors = colors, icon = Icons.AutoMirrored.Filled.KeyboardArrowLeft.asPaintable())
            }
        }
    }
}

@Composable
private fun SearchField(text: String, placeholder: String, edit: (String) -> Unit, submit: () -> Unit) {
    BasicTextField(
        value = text, onValueChange = edit, singleLine = true,
        modifier = Modifier.fillMaxWidth(.92f).heightIn(min = 48.dp)
            .background(SpotfurryColors.SurfaceElevated, RoundedCornerShape(24.dp))
            .semantics { contentDescription = "搜索$placeholder" },
        textStyle = MaterialTheme.typography.bodyMedium.copy(color = Color.White),
        cursorBrush = SolidColor(SpotfurryColors.Emerald),
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search, autoCorrectEnabled = false),
        keyboardActions = KeyboardActions(onSearch = { submit() }, onDone = { submit() }),
        decorationBox = { field ->
            Row(Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Icon(Icons.Filled.Search.asPaintable(), null, Modifier.size(18.dp), tint = Color.White)
                Box(Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
                    if (text.isEmpty()) Text(placeholder, color = SpotfurryColors.TextSecondary,
                        style = MaterialTheme.typography.bodySmall, maxLines = 1)
                    field()
                }
            }
        }
    )
}

@Composable
private fun SearchNote(message: String, error: Boolean = false) {
    Text(message, Modifier.fillMaxWidth(.92f).padding(vertical = 4.dp), textAlign = TextAlign.Center,
        style = MaterialTheme.typography.bodyMedium, color = if (error) SpotfurryColors.Amber else SpotfurryColors.TextSecondary)
}

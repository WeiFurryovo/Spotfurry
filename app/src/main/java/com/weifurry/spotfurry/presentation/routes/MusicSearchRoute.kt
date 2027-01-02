@file:OptIn(com.google.android.horologist.annotations.ExperimentalHorologistApi::class)

package com.weifurry.spotfurry.presentation.routes

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.speech.RecognizerIntent
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.material3.ScreenScaffold
import androidx.wear.compose.material3.Text
import com.google.android.horologist.compose.layout.ScalingLazyColumn
import com.google.android.horologist.compose.layout.ScalingLazyColumnState
import com.google.android.horologist.compose.material.Chip
import com.google.android.horologist.compose.material.Icon
import com.google.android.horologist.images.base.paintable.ImageVectorPaintable.Companion.asPaintable
import com.google.android.horologist.media.ui.material3.components.display.MessageMediaDisplay
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.weifurry.spotfurry.data.spotify.SEARCH_LIMIT
import com.weifurry.spotfurry.data.spotify.SpotifyLibraryClient
import com.weifurry.spotfurry.data.spotify.SpotifyLibraryQuery
import com.weifurry.spotfurry.data.spotify.SpotifyLibrarySong
import com.weifurry.spotfurry.data.spotify.SpotifyLibrarySource
import com.weifurry.spotfurry.data.spotify.SpotifySession
import com.weifurry.spotfurry.playplay.PlayPlayStateBus
import com.weifurry.spotfurry.playplay.libraryRevision
import com.weifurry.spotfurry.playback.WatchQueuePage
import com.weifurry.spotfurry.playback.WatchQueueSeed
import com.weifurry.spotfurry.presentation.components.SwipeToQueueRow
import com.weifurry.spotfurry.presentation.components.TrackSubtitleRow
import com.weifurry.spotfurry.presentation.theme.SpotfurryColors

/** One full-screen list. No dialog over the pager, external input activity or result Intent. */
@Composable
internal fun MusicSearchRoute(
    state: MusicSearchState,
    column: ScalingLazyColumnState,
    session: SpotifySession,
    library: SpotifyLibraryClient,
    visible: Boolean,
    current: () -> Boolean,
    playingUrl: String?,
    playingSlot: Pair<String, Int>?,
    onSong: (WatchQueueSeed) -> Unit,
    onEnqueue: (SpotifyLibrarySong) -> Unit = {},
    onCollection: (SpotifyLibraryQuery) -> Unit,
    onAccount: () -> Unit,
    onBack: () -> Unit
) {
    val context = LocalContext.current
    val historyStore = remember(context) { SearchHistoryStore(context) }
    var history by remember(historyStore) { mutableStateOf(historyStore.load()) }
    val shelf = rememberPlaylistShelf(session, library, visible)
    val focus = LocalFocusManager.current
    val localAvailable = PlayPlayStateBus.flow.collectAsStateWithLifecycle().value.libraryRevision != null
    val web = session.hasSession() || localAvailable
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
    fun recordTerm(value: String) {
        val trimmed = value.trim()
        if (trimmed.isNotEmpty()) history = historyStore.record(trimmed)
    }
    fun submit(source: SearchSource, offset: Int = 0) {
        if (!valid() || state.text.trim() != term) return
        focus.clearFocus()
        recordTerm(term)
        state.submit(source, offset)
    }
    val voiceLauncher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode != Activity.RESULT_OK) return@rememberLauncherForActivityResult
        val spoken = result.data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)
            ?.firstOrNull()?.trim().orEmpty()
        if (spoken.isNotEmpty() && current()) {
            state.edit(spoken)
            recordTerm(spoken)
            state.submitFromKeyboard(web, shelf.available)
        }
    }
    fun startVoiceSearch() {
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_PROMPT, "想听什么？")
        }
        try {
            voiceLauncher.launch(intent)
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(context, "手表未安装语音识别", Toast.LENGTH_SHORT).show()
        } catch (_: SecurityException) {
            Toast.makeText(context, "无法启动语音识别", Toast.LENGTH_SHORT).show()
        }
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
            if (window.source == SearchSource.ALBUM) {
                library.searchAlbums(session, window.term, window.offset, window.binding, ::valid)
            } else {
                library.searchTracks(session, window.term, window.offset,
                    window.source == SearchSource.LIKED, window.binding, ::valid)
            }
        }
    }

    ScreenScaffold(scrollState = column.state, timeText = {}) {
        ScalingLazyColumn(column, Modifier.background(SpotfurryColors.OledBlack)) {
            item(key = "heading") {
                Icon(Icons.Filled.Search.asPaintable(), "搜索", Modifier.size(20.dp), tint = Color.White)
            }
            item(key = "input") {
                val placeholder = when {
                    web && state.catalogSource == SearchSource.ALBUM -> "搜索专辑"
                    web -> "搜索"
                    else -> "搜索歌单"
                }
                Row(
                    modifier = Modifier.fillMaxWidth(.82f),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally)
                ) {
                    SearchField(
                        text = state.text,
                        placeholder = placeholder,
                        edit = state::edit,
                        modifier = Modifier.weight(1f)
                    ) {
                        // Some keyboards commit the last character and press Search in the
                        // same frame. Use the live text, not the previous composition's query.
                        if (current()) {
                            focus.clearFocus()
                            recordTerm(state.text)
                            state.submitFromKeyboard(web, shelf.available)
                        }
                    }
                    Box(
                        modifier = Modifier
                            .size(38.dp)
                            .clip(CircleShape)
                            .background(SpotfurryColors.PillDark)
                            .clickable(role = Role.Button, onClickLabel = "语音搜索", onClick = ::startVoiceSearch),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            Icons.Filled.Mic.asPaintable(),
                            contentDescription = "语音搜索",
                            modifier = Modifier.size(19.dp),
                            tint = Color.White
                        )
                    }
                }
            }
            if (web) {
                item(key = "catalog") {
                    // Before input, choose the keyboard target. With text, submit it immediately.
                    Row(
                        Modifier.fillMaxWidth(.78f).padding(vertical = 2.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        SearchFilterPill(
                            label = "歌曲",
                            selected = state.catalogSource == SearchSource.CATALOG,
                            enabled = window?.loading != true || window.source != SearchSource.CATALOG,
                            modifier = Modifier.weight(1f),
                            onClick = { submit(SearchSource.CATALOG) }
                        )
                        SearchFilterPill(
                            label = "专辑",
                            selected = state.catalogSource == SearchSource.ALBUM,
                            enabled = window?.loading != true || window.source != SearchSource.ALBUM,
                            modifier = Modifier.weight(1f),
                            onClick = { submit(SearchSource.ALBUM) }
                        )
                    }
                }
            }
            if (shelf.available) {
                item(key = "liked") {
                    if (term.isEmpty()) LikedSongsChip {
                        if (valid()) onCollection(SpotifyLibraryQuery(SpotifyLibrarySource.LikedSongs, binding = shelf.binding))
                    }
                    else Chip("搜索已点赞", { submit(SearchSource.LIKED) },
                        enabled = window?.loading != true,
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
                            if (valid()) onCollection(SpotifyLibraryQuery(album, binding = window.binding))
                        }
                    }
                    page == null || queuePage == null -> item(key = "loading") { MessageMediaDisplay(message = "搜索中…") }
                    page.songs.isEmpty() -> item(key = "empty") {
                        SearchNote(if (page.nextOffset != null || window.offset > 0) "本页没有匹配的歌曲" else "没有匹配的歌曲")
                    }
                    else -> items(count = page.songs.size, key = { "song-$it" }) { index ->
                        val song = page.songs[index]
                        val active = queuePage.matchesPlayback(song, index, playingUrl, playingSlot)
                        val artistText = if (song.playable) song.artists.ifBlank { "Spotify" } else "暂不可播放"
                        SwipeToQueueRow(enabled = song.playable, onEnqueue = { onEnqueue(song) }) {
                            Chip(
                                label = {
                                    Text(
                                        text = song.name,
                                        color = if (active) SpotfurryColors.Emerald else Color.White,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        fontWeight = FontWeight.Medium
                                    )
                                },
                                secondaryLabel = {
                                    TrackSubtitleRow(text = artistText, explicit = song.explicit)
                                },
                                onClick = { if (valid() && song.playable) queuePage.select(index)?.let(onSong) },
                                enabled = song.playable,
                                colors = browseColors(active),
                                modifier = if (active) Modifier.semantics { stateDescription = "正在播放" } else Modifier
                            )
                        }
                    }
                }
                if (!window.loading && window.offset > 0) item(key = "prev") {
                    Chip("上一页", { submit(window.source, window.offset - SEARCH_LIMIT) }, colors = colors)
                }
                window.nextOffset?.let { next ->
                    item(key = "next") { Chip("下一页", { submit(window.source, next) }, colors = colors) }
                }
            }
            if (term.isEmpty() && history.isNotEmpty()) {
                item(key = "history-heading") { SearchNote("最近搜索") }
                items(count = history.size, key = { "history-$it" }) { index ->
                    val past = history[index]
                    Chip(
                        label = past,
                        onClick = {
                            if (current()) {
                                state.edit(past)
                                recordTerm(past)
                                state.submitFromKeyboard(web, shelf.available)
                            }
                        },
                        icon = Icons.Filled.History.asPaintable(),
                        colors = colors
                    )
                }
                item(key = "clear-history") {
                    Chip(
                        label = "清除搜索历史",
                        onClick = { history = historyStore.clear() },
                        icon = Icons.Filled.DeleteOutline.asPaintable(),
                        colors = colors
                    )
                }
            }
            if (!web) item(key = "account") {
                Chip("登录 Spotify 账号", onAccount, secondaryLabel = "用于在线搜歌",
                    icon = Icons.Filled.AccountCircle.asPaintable(), colors = colors)
            }
            if (state.text.isNotEmpty()) item(key = "clear") {
                Chip("清除搜索", { state.edit("") }, icon = Icons.Filled.Close.asPaintable(), colors = colors)
            }
            if (shelf.available && term.isNotEmpty() && matches.isNotEmpty()) {
                item(key = "playlists") { SearchNote("匹配的歌单 · ${matches.size}") }
                playlistRows(matches, column.state, visible, showDetails = false) {
                    if (valid() && term == state.text.trim()) onCollection(SpotifyLibraryQuery(it, binding = shelf.binding))
                }
            }
        }
    }
}

@Composable
private fun SearchField(
    text: String,
    placeholder: String,
    edit: (String) -> Unit,
    modifier: Modifier = Modifier,
    submit: () -> Unit
) {
    BasicTextField(
        value = text, onValueChange = edit, singleLine = true,
        modifier = modifier.heightIn(min = 40.dp)
            .background(SpotfurryColors.PillDark, RoundedCornerShape(50))
            .semantics { contentDescription = "搜索$placeholder" },
        textStyle = MaterialTheme.typography.bodyMedium.copy(color = Color.White),
        cursorBrush = SolidColor(SpotfurryColors.Emerald),
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search, autoCorrectEnabled = false),
        keyboardActions = KeyboardActions(onSearch = { submit() }, onDone = { submit() }),
        decorationBox = { field ->
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally)
            ) {
                Icon(Icons.Filled.Search.asPaintable(), null, Modifier.size(18.dp), tint = SpotfurryColors.TextSecondary)
                Box(
                    if (text.isEmpty()) Modifier else Modifier.weight(1f),
                    contentAlignment = Alignment.CenterStart
                ) {
                    if (text.isEmpty()) Text(
                        placeholder, color = SpotfurryColors.TextSecondary,
                        style = MaterialTheme.typography.titleSmall, maxLines = 1
                    )
                    field()
                }
            }
        }
    )
}

@Composable
private fun SearchFilterPill(
    label: String,
    selected: Boolean,
    enabled: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    Box(
        modifier = modifier
            .height(34.dp)
            .clip(CircleShape)
            .background(if (selected) Color(0xFF333333) else SpotfurryColors.PillDark)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = label,
            color = if (selected) Color.White else SpotfurryColors.TextSecondary,
            fontSize = 12.5.sp,
            fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
            maxLines = 1
        )
    }
}

@Composable
private fun SearchNote(message: String, error: Boolean = false) {
    Text(message, Modifier.fillMaxWidth(.92f).padding(vertical = 4.dp), textAlign = TextAlign.Center,
        style = MaterialTheme.typography.bodyMedium, color = if (error) SpotfurryColors.Amber else SpotfurryColors.TextSecondary)
}

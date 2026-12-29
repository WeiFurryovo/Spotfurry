@file:OptIn(com.google.android.horologist.annotations.ExperimentalHorologistApi::class)

package com.weifurry.spotfurry.presentation.routes

import android.app.Activity
import android.app.RemoteInput
import android.content.ActivityNotFoundException
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.wear.compose.material3.IconButtonDefaults
import androidx.wear.compose.material3.ScreenScaffold
import androidx.wear.input.RemoteInputIntentHelper
import com.google.android.horologist.compose.layout.ScalingLazyColumn
import com.google.android.horologist.compose.layout.rememberResponsiveColumnState
import com.google.android.horologist.compose.material.Chip
import com.google.android.horologist.compose.material.Icon
import com.google.android.horologist.images.base.paintable.BitmapPaintable.Companion.asPaintable
import com.google.android.horologist.images.base.paintable.ImageVectorPaintable.Companion.asPaintable
import com.google.android.horologist.media.ui.material3.components.MediaArtwork
import com.google.android.horologist.media.ui.material3.components.controls.MediaButton
import com.google.android.horologist.media.ui.material3.components.display.MessageMediaDisplay
import com.weifurry.spotfurry.data.spotify.*
import com.weifurry.spotfurry.playplay.PlayPlayStateBus
import com.weifurry.spotfurry.presentation.components.rememberSpotifyArtwork
import com.weifurry.spotfurry.presentation.theme.SpotfurryColors
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first

private const val SEARCH = "playlist-filter"
internal val likedGradient = Brush.linearGradient(listOf(Color(0xFF450AF5), Color(0xFF8E88DC), Color(0xFFC4EFD9)))

@Composable
internal fun HomeRoute(
    session: SpotifySession,
    client: SpotifyLibraryClient,
    onLibrary: () -> Unit,
    onSettings: () -> Unit,
    onPlayer: () -> Unit,
    onOpen: (SpotifyLibrarySource) -> Unit,
    playingTitle: String?
) {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val account = session.accountChanges.collectAsStateWithLifecycle().value
    val connection by PlayPlayStateBus.flow.collectAsStateWithLifecycle()
    val alternateLibrary = connection.enabled && connection.authorized
    val available = session.hasSession() || alternateLibrary
    var page by remember(account, available, alternateLibrary) { mutableStateOf<SpotifyLibraryPage?>(null) }
    var error by remember(account, available, alternateLibrary) { mutableStateOf<String?>(null) }
    var filter by remember(account, available, alternateLibrary) { mutableStateOf("") }
    val input = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            filter = result.data?.let(RemoteInput::getResultsFromIntent)?.getCharSequence(SEARCH)
                ?.toString()?.trim()?.take(80).orEmpty()
        }
    }
    BackHandler(filter.isNotEmpty()) { filter = "" }
    LaunchedEffect(account, available, alternateLibrary, lifecycle, client) {
        if (!available) return@LaunchedEffect
        lifecycle.currentStateFlow.first { it.isAtLeast(Lifecycle.State.RESUMED) }
        val result = client.load(session, SpotifyLibraryQuery())
        currentCoroutineContext().ensureActive()
        if (account == session.accountGeneration()) {
            result.onSuccess { page = it }.onFailure { error = it.spotifyLibraryHint() }
        }
    }
    val entries = page?.entries.orEmpty().filterIsInstance<SpotifyLibraryPlaylist>()
        .filter { it.name.contains(filter, ignoreCase = true) }
    val colors = browseColors()
    val buttons = IconButtonDefaults.filledIconButtonColors(
        containerColor = SpotfurryColors.SurfaceElevated, contentColor = SpotfurryColors.TextSecondary
    )
    val column = rememberResponsiveColumnState(
        contentPadding = { PaddingValues(start = 2.dp, end = 2.dp, top = 7.dp, bottom = 52.dp) },
        verticalArrangement = Arrangement.spacedBy(6.dp)
    )
    ScreenScaffold(scrollState = column.state, timeText = {}) {
        ScalingLazyColumn(column) {
            item { Icon(Icons.Filled.Home.asPaintable(), "浏览音乐", Modifier.size(20.dp), tint = Color.White) }
            item {
                Row(Modifier.fillMaxWidth(.67f), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    MediaButton(
                        onClick = {
                            val intent = RemoteInputIntentHelper.createActionRemoteInputIntent()
                            RemoteInputIntentHelper.putRemoteInputsExtra(intent, listOf(
                                RemoteInput.Builder(SEARCH).setLabel("搜索当前页歌单").build()
                            ))
                            try {
                                input.launch(intent)
                            } catch (_: ActivityNotFoundException) {
                                Toast.makeText(context, "手表不支持文字输入", Toast.LENGTH_SHORT).show()
                            }
                        },
                        icon = Icons.Filled.Search, contentDescription = "搜索当前页歌单",
                        modifier = Modifier.weight(1f).height(48.dp), buttonPadding = PaddingValues(vertical = 4.dp),
                        iconSize = 26.dp, colors = buttons, shape = RoundedCornerShape(50)
                    )
                    MediaButton(
                        onLibrary, Icons.Filled.LibraryMusic, "音乐库", Modifier.weight(1f).height(48.dp),
                        buttonPadding = PaddingValues(vertical = 4.dp), iconSize = 25.dp, colors = buttons,
                        shape = RoundedCornerShape(50)
                    )
                }
            }
            if (filter.isEmpty()) {
                item(key = "liked") {
                    Chip(
                        label = "已点赞的歌曲", onClick = { onOpen(SpotifyLibrarySource.LikedSongs) },
                        colors = colors, largeIcon = true,
                        icon = {
                            Icon(Icons.Filled.Favorite.asPaintable(), null,
                                Modifier.size(48.dp).clip(RoundedCornerShape(4.dp)).background(likedGradient).padding(14.dp),
                                tint = Color.White)
                        }
                    )
                }
            } else {
                item {
                    Chip("清除搜索", { filter = "" }, secondaryLabel = filter, icon = Icons.Filled.Close.asPaintable(), colors = colors)
                }
            }
            if (playingTitle != null && filter.isEmpty()) {
                item(key = "playing") {
                    Chip(playingTitle, onPlayer, icon = Icons.Filled.GraphicEq.asPaintable(), colors = browseColors(true))
                }
            }
            entries.forEachIndexed { index, playlist ->
                item(key = "shelf-$index-${playlist.id}") {
                    val bitmap = rememberSpotifyArtwork(playlist.coverUrl)
                    Chip(
                        label = playlist.name, onClick = {
                            if (account == session.accountGeneration()) onOpen(playlist)
                        },
                        colors = colors, largeIcon = true,
                        icon = {
                            val size = Modifier.size(48.dp).clip(RoundedCornerShape(4.dp))
                            if (bitmap == null) Icon(Icons.Filled.Album.asPaintable(), null,
                                size.background(SpotfurryColors.SurfaceElevated).padding(9.dp))
                            else key(bitmap) { MediaArtwork(bitmap.asPaintable(), null, size) }
                        }
                    )
                }
            }
            when {
                !available -> item { Chip("登录 Spotify", onSettings, icon = Icons.Filled.AccountCircle.asPaintable(), colors = colors) }
                error != null -> item { Chip("查看音乐库", { onOpen(SpotifyLibrarySource.Playlists) }, secondaryLabel = error, colors = colors) }
                page == null -> item { MessageMediaDisplay(message = "正在加载歌单…") }
                entries.isEmpty() && filter.isNotEmpty() -> item { MessageMediaDisplay(message = "当前页没有匹配的歌单") }
                page?.next != null -> item { Chip("全部歌单", { onOpen(SpotifyLibrarySource.Playlists) }, colors = colors) }
            }
            if (playingTitle == null || filter.isNotEmpty()) {
                item { Chip("播放器", onPlayer, icon = Icons.Filled.PlayCircle.asPaintable(), colors = colors) }
            }
            item { Chip("设置", onSettings, icon = Icons.Filled.Settings.asPaintable(), colors = colors) }
        }
    }
}

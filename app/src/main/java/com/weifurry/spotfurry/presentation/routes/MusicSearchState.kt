package com.weifurry.spotfurry.presentation.routes

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.weifurry.spotfurry.data.spotify.AlbumSearchPage
import com.weifurry.spotfurry.data.spotify.Denial
import com.weifurry.spotfurry.data.spotify.LAST_SEARCH_OFFSET
import com.weifurry.spotfurry.data.spotify.MAX_SEARCH_TEXT
import com.weifurry.spotfurry.data.spotify.MusicSearchPage
import com.weifurry.spotfurry.data.spotify.SEARCH_LIMIT
import com.weifurry.spotfurry.data.spotify.SpotifyApiException
import com.weifurry.spotfurry.data.spotify.spotifyLibraryHint
import com.weifurry.spotfurry.data.spotify.SpotifyLibraryPage
import com.weifurry.spotfurry.data.spotify.SpotifyLibrarySong
import com.weifurry.spotfurry.data.spotify.SpotifySessionException
import com.weifurry.spotfurry.data.spotify.TrackSearchPage
import com.weifurry.spotfurry.data.spotify.spotifyHint
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal enum class SearchSource(val title: String) {
    CATALOG("Spotify 歌曲"), ALBUM("公开专辑"), LIKED("已点赞的歌曲")
}

// One in-memory page per explicit submission. Identity, not text equality, fences late results.
internal class SearchWindow(val source: SearchSource, val term: String, val offset: Int) {
    private var result by mutableStateOf<MusicSearchPage?>(null)
    val page get() = result as? TrackSearchPage
    val albumPage get() = result as? AlbumSearchPage
    val nextOffset get() = result?.nextOffset
    var error by mutableStateOf<String?>(null)
        private set
    val loading get() = result == null && error == null

    suspend fun load(current: () -> Boolean, request: suspend () -> Result<MusicSearchPage>) {
        if (!loading || !current()) return
        val result = try {
            request()
        } catch (failure: Exception) {
            Result.failure(failure)
        }
        // A cancelled screen must never update its UI. A timeout inside an otherwise
        // active request, however, needs to release the spinner and allow a retry.
        currentCoroutineContext().ensureActive()
        if (!current() || !loading) return
        result.onSuccess { value ->
            if ((value is AlbumSearchPage) == (source == SearchSource.ALBUM)) this.result = value
            else error = "搜索结果格式异常，请重试"
        }.onFailure { failure ->
            error = when {
                failure is TimeoutCancellationException -> "搜索超时，请重试"
                failure is CancellationException -> throw failure
                failure is SpotifyApiException && failure.statusCode == 403 &&
                    failure.denial == Denial.UNKNOWN && source != SearchSource.LIKED ->
                    "Spotify 拒绝搜索${if (source == SearchSource.ALBUM) "专辑" else "歌曲"}（403）"
                failure is SpotifySessionException && failure.reason == "DATA" -> "搜索结果格式异常，请重试"
                source == SearchSource.LIKED -> failure.spotifyLibraryHint()
                failure is SpotifyApiException && failure.statusCode == 404 -> "在线搜索暂不可用（404）"
                else -> failure.spotifyHint()
            }
        }
    }
}

internal class MusicSearchState(initialSource: SearchSource = SearchSource.CATALOG) {
    var catalogSource by mutableStateOf(initialSource)
        private set
    var text by mutableStateOf("")
        private set
    var window by mutableStateOf<SearchWindow?>(null)
        private set

    fun edit(raw: String) {
        // Bound pasted text and never split a supplementary code point at the limit.
        val value = buildString {
            for (c in raw.take(MAX_SEARCH_TEXT)) append(if (c.isISOControl()) ' ' else c)
        }.dropLastWhile { it.isHighSurrogate() }
        if (value == text || !Charsets.UTF_8.newEncoder().canEncode(value)) return
        text = value
        window = null
    }

    fun submitFromKeyboard(web: Boolean, library: Boolean) {
        if (window?.loading == true) return
        when {
            web -> submit(catalogSource)
            library -> submit(SearchSource.LIKED)
        }
    }

    fun submit(source: SearchSource, offset: Int = 0) {
        val term = text.trim()
        val maxOffset = if (source == SearchSource.LIKED) Int.MAX_VALUE - SEARCH_LIMIT else LAST_SEARCH_OFFSET
        if (offset !in 0..maxOffset || offset % SEARCH_LIMIT != 0) return
        if (source != SearchSource.LIKED) catalogSource = source
        if (term.isEmpty()) return
        val prior = window
        if (prior?.loading == true && prior.source == source && prior.offset == offset) return
        window = SearchWindow(source, term, offset)
    }
}

// The existing library transport receives only a page number, never the search term.
internal fun SpotifyLibraryPage.matchLikedSongs(term: String): TrackSearchPage {
    val words = term.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
    val songs = entries.filterIsInstance<SpotifyLibrarySong>().filter { song ->
        words.all { song.name.contains(it, ignoreCase = true) || song.artists.contains(it, ignoreCase = true) }
    }
    return TrackSearchPage(songs, next?.offset)
}

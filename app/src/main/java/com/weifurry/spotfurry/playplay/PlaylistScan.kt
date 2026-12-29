package com.weifurry.spotfurry.playplay

import com.weifurry.spotfurry.data.spotify.SpotifyLibraryPlaylist
import com.weifurry.spotfurry.data.spotify.SpotifyLibraryQuery
import com.weifurry.spotfurry.data.spotify.SpotifyLibrarySource

internal class PlaylistScan(
    val rows: List<SpotifyLibraryPlaylist>,
    val total: Int?,
    val next: SpotifyLibraryQuery?,
    val stats: PlaylistScanStats
)

internal enum class PlaylistScanReason {
    TOTAL, NOT_TRUNCATED, LOOKAHEAD, PAGE_LIMIT,
    NO_PROGRESS, LENGTH_CONFLICT, OFFSET_OVERFLOW, INVALID_CHUNK, INVALID_QUERY
}

// Count attempted reads, but only count rows from validated chunks. No request or row data.
internal data class PlaylistScanStats(
    val rawCount: Int,
    val playlistCount: Int,
    val pages: Int,
    val totalRawLength: Int?,
    val reason: PlaylistScanReason
) {
    val complete: Boolean get() = reason == PlaylistScanReason.TOTAL || reason == PlaylistScanReason.NOT_TRUNCATED
}

internal class PlaylistScanException(val stats: PlaylistScanStats) :
    IllegalArgumentException("Rootlist scan: ${stats.reason}")

/** [read] takes a raw rootlist offset, whereas [query] counts only visible playlists. */
internal fun scanPlaylists(
    query: SpotifyLibraryQuery,
    maxPages: Int,
    read: (Int) -> PlayPlayLibraryClient.RootlistChunk
): PlaylistScan {
    var rawCount = 0
    var playlistCount = 0
    var pages = 0
    var totalRawLength: Int? = null

    fun stats(reason: PlaylistScanReason) = PlaylistScanStats(rawCount, playlistCount, pages, totalRawLength, reason)
    fun fail(reason: PlaylistScanReason): Nothing = throw PlaylistScanException(stats(reason))

    if (query.source != SpotifyLibrarySource.Playlists) fail(PlaylistScanReason.INVALID_QUERY)
    val pageEnd = query.offset + query.pageSize // SpotifyLibraryQuery bounds the offset.
    val rows = ArrayList<SpotifyLibraryPlaylist>(query.pageSize)

    fun finish(reason: PlaylistScanReason): PlaylistScan {
        val snapshot = stats(reason)
        return PlaylistScan(
            rows = rows,
            total = if (snapshot.complete) playlistCount else null,
            next = if (playlistCount > pageEnd) query.next() else null,
            stats = snapshot
        )
    }

    while (pages < maxPages) {
        pages++
        val chunk = try {
            read(rawCount)
        } catch (_: IllegalArgumentException) {
            // Parsing errors may contain the raw response. Do not retain the message or cause.
            fail(PlaylistScanReason.INVALID_CHUNK)
        }
        if (chunk.rawCount < chunk.playlists.size || (chunk.totalRawLength ?: 0) < 0) {
            fail(PlaylistScanReason.INVALID_CHUNK)
        }
        val length = chunk.totalRawLength ?: totalRawLength
        if (totalRawLength != null && length != totalRawLength) fail(PlaylistScanReason.LENGTH_CONFLICT)
        totalRawLength = length

        // Only an initial, untruncated empty array can establish an empty directory.
        if (chunk.rawCount == 0 && (pages > 1 || chunk.truncated || (length ?: 0) > 0)) {
            fail(PlaylistScanReason.NO_PROGRESS)
        }
        if (chunk.rawCount > Int.MAX_VALUE - rawCount) fail(PlaylistScanReason.OFFSET_OVERFLOW)
        val rawEnd = rawCount + chunk.rawCount
        if (length != null && (rawEnd > length || (rawEnd == length && chunk.truncated))) {
            fail(PlaylistScanReason.LENGTH_CONFLICT)
        }

        // Copy just the intersection; neither earlier rows nor the lookahead need to be retained.
        val first = maxOf(0, query.offset - playlistCount)
        val last = minOf(chunk.playlists.size, pageEnd - playlistCount)
        if (first < last) rows.addAll(chunk.playlists.subList(first, last))
        rawCount = rawEnd
        playlistCount += chunk.playlists.size // Bounded by the checked raw count.

        // A missing/false flag cannot end a short chunk when we know the raw length.
        if (rawCount == length) return finish(PlaylistScanReason.TOTAL)
        if (length == null && !chunk.truncated) return finish(PlaylistScanReason.NOT_TRUNCATED)
        if (playlistCount > pageEnd) return finish(PlaylistScanReason.LOOKAHEAD)
    }

    // No confirmed next row: don't skip unseen slots or manufacture a cursor beyond the cap.
    // Keep a usable page, but PAGE_LIMIT and a null total distinguish it from a confirmed end.
    if (rows.isEmpty()) fail(PlaylistScanReason.PAGE_LIMIT)
    return finish(PlaylistScanReason.PAGE_LIMIT)
}

package com.weifurry.spotfurry.presentation.routes

import com.weifurry.spotfurry.data.spotify.LibraryOrigin
import com.weifurry.spotfurry.data.spotify.LibraryRead
import com.weifurry.spotfurry.data.spotify.LibraryReport
import com.weifurry.spotfurry.data.spotify.SpotifyApiException
import com.weifurry.spotfurry.data.spotify.spotifyLibraryHint
import com.weifurry.spotfurry.playplay.PlaylistScanException
import com.weifurry.spotfurry.playplay.PlaylistScanReason
import com.weifurry.spotfurry.playplay.PlaylistScanStats
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LibraryDiagnosticRowsTest {
    @Test fun webDenialAndLocalScanConflictHaveDifferentOutcomes() {
        val report = LibraryReport.from(LibraryOrigin.WEB, Result.failure<Unit>(SpotifyApiException(403)))
        assertEquals("收藏专辑 · Web\nHTTP 403", report.summary(LibraryRead.SAVED_ALBUMS))
        val stats = PlaylistScanStats(12, 0, 2, 14, PlaylistScanReason.LENGTH_CONFLICT)
        val error = PlaylistScanException(stats)
        val local = LibraryReport.from(LibraryOrigin.LOCAL, Result.failure<Unit>(error))
        assertEquals("歌单目录 · 本机\n数据异常", local.summary(LibraryRead.PLAYLISTS))
        assertEquals("总数冲突", local.scan?.reason?.label())
        assertFalse(error.spotifyLibraryHint().contains("暂无"))
    }

    @Test fun limitedReadNeverImpliesSuccessOrEmptyAccount() {
        val stats = PlaylistScanStats(1000, 0, 10, null, PlaylistScanReason.PAGE_LIMIT)
        val error = PlaylistScanException(stats)
        val report = LibraryReport.from(LibraryOrigin.LOCAL, Result.failure<Unit>(error))
        assertEquals("歌单目录 · 本机\n扫描受限", report.summary(LibraryRead.PLAYLISTS))
        assertTrue(error.spotifyLibraryHint().contains("上限"))
    }
}

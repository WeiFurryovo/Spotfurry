package com.weifurry.spotfurry.playplay

import com.weifurry.spotfurry.data.spotify.SpotifyLibraryAlbum
import com.weifurry.spotfurry.data.spotify.SpotifyLibraryPlaylist
import com.weifurry.spotfurry.data.spotify.SpotifyLibraryQuery
import com.weifurry.spotfurry.data.spotify.SpotifyLibrarySong
import com.weifurry.spotfurry.data.spotify.SpotifyLibrarySource
import com.weifurry.spotfurry.data.spotify.SpotifySessionException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class PlayPlayLibraryParserTest {
    @Test
    fun parsesRootlistChunkAndSkipsFolderMarkers() {
        val id1 = "A".repeat(22)
        val id2 = "B".repeat(22)
        val body = """
            {
              "length": 4,
              "contents": {
                "truncated": false,
                "items": [
                  {"uri": "spotify:start-group:123456:Folder"},
                  {"uri": "spotify:playlist:$id1"},
                  {"uri": "spotify:end-group:123456"},
                  {"uri": "spotify:playlist:$id2"}
                ],
                "metaItems": [
                  {},
                  {"length": 42, "attributes": {"name": "通勤歌单"}},
                  {},
                  {"length": 7, "attributes": {}}
                ]
              }
            }
        """.trimIndent()

        val chunk = PlayPlayLibraryClient.parseRootlistChunk(body)
        assertEquals(4, chunk.rawCount)
        assertEquals(4, chunk.totalRawLength)
        assertFalse(chunk.truncated)
        assertEquals(2, chunk.playlists.size)
        assertEquals(SpotifyLibraryPlaylist(id1, "通勤歌单", 42), chunk.playlists[0])
        assertEquals(SpotifyLibraryPlaylist(id2, "歌单", 7), chunk.playlists[1])
    }

    @Test
    fun legacyPlaylistUsesOriginalMetadataSlotEvenWithUnreadableNeighbors() {
        val id = "x9".repeat(11)
        val chunk = PlayPlayLibraryClient.parseRootlistChunk("""
            {"length":4,"contents":{
              "items":[null,{"uri":"spotify:playlist:bad"},{"uri":"spotify:user:a%20b:playlist:$id"}],
              "metaItems":[{}, {"length":99}, {"length":2,"attributes":{"name":"Legacy"}}],
              "truncated":true
            }}
        """.trimIndent())
        assertEquals(3, chunk.rawCount)
        assertEquals(4, chunk.totalRawLength)
        assertTrue(chunk.truncated)
        assertEquals(listOf(SpotifyLibraryPlaylist(id, "Legacy", 2)), chunk.playlists)
    }

    @Test
    fun acceptsExplicitEmptyPagesAndFoldersOnly() {
        for (body in listOf(
            """{"length":0}""",
            """{"length":0,"contents":{}}""",
            """{"contents":{"items":[]}}""",
            """{"length":0,"contents":{"items":[],"truncated":false}}"""
        )) {
            val chunk = PlayPlayLibraryClient.parseRootlistChunk(body)
            assertTrue(chunk.playlists.isEmpty())
            assertEquals(0, chunk.rawCount)
            assertFalse(chunk.truncated)
        }
        val folders = PlayPlayLibraryClient.parseRootlistChunk("""
            {"length":2,"contents":{"items":[{"uri":"spotify:start-group:1:Folder"},{"uri":"spotify:end-group:1"}]}}
        """.trimIndent())
        assertTrue(folders.playlists.isEmpty())
        assertEquals(2, folders.rawCount)
        val end = PlayPlayLibraryClient.parseRootlistChunk("""{"length":2,"contents":{"items":[]}}""", rawOffset = 2)
        assertEquals(0, end.rawCount)
    }

    @Test
    fun incompleteOrMalformedRootlistsAreNotEmptyLibraries() {
        for (body in listOf(
            "", "[]", "{}", """{"length":1}""", """{"contents":{}}""",
            """{"length":0,"contents":null}""",
            """{"length":0,"contents":{"items":{}}}""",
            """{"length":-1,"contents":{"items":[]}}""",
            """{"length":2,"contents":{"items":[]}}""",
            """{"contents":{"items":[],"truncated":true}}""",
            """{"contents":{"items":[],"truncated":42}}""",
            """{"contents":{"items":[],"metaItems":[{}]}}""",
            """{"contents":{"items":[],"metaItems":{}}}""",
            """{"contents":{"items":[null,{}, {"uri":5}]}}"""
        )) {
            assertThrows(body, IllegalArgumentException::class.java) { PlayPlayLibraryClient.parseRootlistChunk(body) }
        }
    }

    @Test
    fun unknownOrMalformedPlaylistUrisAreNotFolderMarkers() {
        val id = "Z".repeat(22)
        for (uri in listOf(
            "spotify:playlist:short", "spotify:user::playlist:$id", "spotify:user:a:b:playlist:$id",
            "spotify:user:a:playlist:$id:extra", "spotify:other:$id", "spotify:playlist:$id?extra"
        )) {
            val body = """{"contents":{"items":[{"uri":"spotify:end-group:1"},{"uri":"$uri"}]}}"""
            assertThrows(uri, IllegalArgumentException::class.java) { PlayPlayLibraryClient.parseRootlistChunk(body) }
        }
    }

    @Test
    fun parsesPathfinderLikedSongsPage() {
        val trackId = "C".repeat(22)
        val cover = "https://i.scdn.co/image/${"a".repeat(40)}"
        val json = Json.parseToJsonElement(
            """
            {
              "data": {
                "me": {
                  "library": {
                    "tracks": {
                      "totalCount": 15,
                      "items": [
                        {
                          "addedAt": {"isoString": "2026-01-01T00:00:00Z"},
                          "track": {
                            "_uri": "spotify:track:$trackId",
                            "data": {
                              "name": "Night Run",
                              "artists": {
                                "items": [
                                  {"profile": {"name": "Artist One"}},
                                  {"data": {"profile": {"name": "Artist Two"}}}
                                ]
                              },
                              "albumOfTrack": {
                                "coverArt": {
                                  "sources": [
                                    {"url": "$cover", "width": 300, "height": 300}
                                  ]
                                }
                              },
                              "playability": {"playable": true}
                            }
                          }
                        }
                      ]
                    }
                  }
                }
              }
            }
            """.trimIndent()
        ).jsonObject

        val page = PlayPlayLibraryClient.parseLikedSongsResponse(
            SpotifyLibraryQuery(SpotifyLibrarySource.LikedSongs, offset = 0),
            json
        )
        assertEquals(15, page.total)
        assertNotNull(page.next)
        assertEquals(10, page.next?.offset)
        val song = page.entries.single() as SpotifyLibrarySong
        assertEquals(trackId, song.id)
        assertEquals("Night Run", song.name)
        assertEquals("Artist One / Artist Two", song.artists)
        assertTrue(song.playable)
        assertEquals(cover, song.coverUrl)
    }

    @Test
    fun parsesPlaylistV2AndDecoratedTracks() {
        val t1 = "D".repeat(22)
        val t2 = "E".repeat(22)
        val playlistBody = """
            {
              "length": 2,
              "contents": {
                "items": [
                  {"uri": "spotify:track:$t1"},
                  {"uri": "spotify:local:foo:bar:baz:123"},
                  {"uri": "spotify:track:$t2"}
                ]
              }
            }
        """.trimIndent()
        val v2 = PlayPlayLibraryClient.parsePlaylistV2Page(playlistBody)
        assertEquals(2, v2.totalLength)
        assertEquals(listOf("spotify:track:$t1", null, "spotify:track:$t2"), v2.trackUris)

        val decoratedJson = Json.parseToJsonElement(
            """
            {
              "data": {
                "tracks": [
                  {
                    "uri": "spotify:track:$t1",
                    "name": "First",
                    "artists": {"items": [{"profile": {"name": "Solo"}}]},
                    "playability": {"playable": true}
                  },
                  {
                    "data": {
                      "uri": "spotify:track:$t2",
                      "name": "Second",
                      "artists": {"items": [{"profile": {"name": "Band"}}]},
                      "playability": {"playable": false}
                    }
                  }
                ]
              }
            }
            """.trimIndent()
        ).jsonObject

        val map = PlayPlayLibraryClient.parseDecoratedTracks(decoratedJson)
        assertEquals("First", map[t1]?.name)
        assertEquals("Solo", map[t1]?.artists)
        assertTrue(map[t1]?.playable == true)
        assertEquals("Second", map[t2]?.name)
        assertFalse(map[t2]?.playable == true)
        assertNull(map["missing"])
    }

    @Test
    fun scanInheritsLengthAfterAShortFirstBatchWithNoFlag() {
        val id = "P".repeat(22)
        val offsets = mutableListOf<Int>()
        val result = scanPlaylists(SpotifyLibraryQuery(), maxPages = 3) { offset ->
            offsets += offset
            val body = when (offset) {
                0 -> """{"length":4,"contents":{"items":[{"uri":"spotify:playlist:$id"}]}}"""
                1 -> """{"contents":{"items":[{"uri":"spotify:start-group:1:F"}],"truncated":false}}"""
                2 -> """{"contents":{"items":[{"uri":"spotify:user:u:playlist:$id"},{"uri":"spotify:end-group:1"}]}}"""
                else -> error("Unexpected read")
            }
            PlayPlayLibraryClient.parseRootlistChunk(body, offset)
        }
        assertEquals(listOf(0, 1, 2), offsets)
        assertEquals(listOf(id, id), result.rows.map { it.id })
        assertEquals(2, result.total)
        assertNull(result.next)
        assertEquals(PlaylistScanStats(4, 2, 3, 4, PlaylistScanReason.TOTAL), result.stats)
    }

    @Test
    fun scanContinuesAfterFirstFolderOnlyBatchWithFalseFlag() {
        val list = syntheticPlaylists(1)
        val result = scanPlaylists(SpotifyLibraryQuery(), 2) { offset ->
            when (offset) {
                0 -> chunk(raw = 2, length = 3, truncated = false)
                2 -> chunk(list)
                else -> error("Unexpected read")
            }
        }
        assertEquals(list, result.rows)
        assertEquals(1, result.total)
        assertTrue(result.stats.complete)
    }

    @Test
    fun scanKeepsOnlyRequestedRowsAndStopsAtFirstVisibleLookahead() {
        val lists = syntheticPlaylists(21)
        val result = scanPlaylists(SpotifyLibraryQuery(offset = 10), 10) { offset ->
            when (offset) {
                0 -> chunk(lists.take(12), raw = 14, length = 100)
                14 -> chunk(lists.subList(12, 20), raw = 9)
                23 -> chunk(raw = 2)
                25 -> chunk(lists.takeLast(1))
                else -> error("Unexpected read")
            }
        }
        assertEquals(lists.subList(10, 20), result.rows)
        assertNull(result.total)
        assertEquals(20, result.next?.offset)
        assertEquals(PlaylistScanStats(26, 21, 4, 100, PlaylistScanReason.LOOKAHEAD), result.stats)
    }

    @Test
    fun scanWithoutLengthUsesFlagsAndCountsFinalBatchEvenWithLookahead() {
        val lists = syntheticPlaylists(12)
        fun page(start: Int) = scanPlaylists(SpotifyLibraryQuery(offset = start), 3) { offset ->
            when (offset) {
                0 -> chunk(lists.take(4), raw = 6, truncated = true)
                6 -> chunk(lists.drop(4), truncated = false)
                else -> error("Unexpected read")
            }
        }
        val first = page(0)
        assertEquals(lists.take(10), first.rows)
        assertEquals(10, first.next?.offset)
        assertEquals(12, first.total)
        assertEquals(PlaylistScanReason.NOT_TRUNCATED, first.stats.reason)
        val last = page(10)
        assertEquals(lists.drop(10), last.rows)
        assertNull(last.next)
        assertEquals(12, last.total)
        assertTrue(page(20).rows.isEmpty())
    }

    @Test
    fun scanAcceptsGenuineEmptyAndCompleteFolderOnlyDirectories() {
        for (batch in listOf(chunk(), chunk(length = 0), chunk(raw = 2, length = 2))) {
            val result = scanPlaylists(SpotifyLibraryQuery(), 1) { batch }
            assertTrue(result.rows.isEmpty())
            assertEquals(0, result.total)
            assertNull(result.next)
            assertTrue(result.stats.complete)
        }
    }

    @Test
    fun scanAtCapKeepsUsableRowsWithoutClaimingAnEndOrSkippingMissingSlots() {
        for (count in listOf(1, 10)) {
            val lists = syntheticPlaylists(count)
            val result = scanPlaylists(SpotifyLibraryQuery(), 1) { chunk(lists, truncated = true) }
            assertEquals(lists, result.rows)
            assertNull(result.total)
            assertNull(result.next)
            assertFalse(result.stats.complete)
            assertEquals(PlaylistScanReason.PAGE_LIMIT, result.stats.reason)
        }
    }

    @Test
    fun scanAtCapNeverConfusesFoldersOrEarlierRowsWithAnEmptyRequestedPage() {
        for (start in listOf(0, 10)) {
            val failure = assertThrows(PlaylistScanException::class.java) {
                scanPlaylists(SpotifyLibraryQuery(offset = start), 2) { offset ->
                    if (offset == 0) chunk(syntheticPlaylists(start), raw = 10, length = 30) else chunk(raw = 2)
                }
            }
            assertEquals(PlaylistScanStats(12, start, 2, 30, PlaylistScanReason.PAGE_LIMIT), failure.stats)
        }
    }

    @Test
    fun scanRejectsConflictingLengthsAndTruncationAtDeclaredEnd() {
        for (batch in listOf(chunk(raw = 1, length = 4), chunk(raw = 3), chunk(raw = 2, truncated = true))) {
            val failure = assertThrows(PlaylistScanException::class.java) {
                scanPlaylists(SpotifyLibraryQuery(), 2) { offset ->
                    if (offset == 0) chunk(raw = 1, length = 3) else batch
                }
            }
            assertEquals(PlaylistScanStats(1, 0, 2, 3, PlaylistScanReason.LENGTH_CONFLICT), failure.stats)
        }
    }

    @Test
    fun scanRejectsEmptyContinuationAndChecksRawOffsetOverflow() {
        for (first in listOf(chunk(raw = 2, length = 3), chunk(raw = 2, truncated = true))) {
            val failure = assertThrows(PlaylistScanException::class.java) {
                scanPlaylists(SpotifyLibraryQuery(), 10) { if (it == 0) first else chunk() }
            }
            assertEquals(PlaylistScanReason.NO_PROGRESS, failure.stats.reason)
            assertEquals(2, failure.stats.pages)
        }
        val overflow = assertThrows(PlaylistScanException::class.java) {
            scanPlaylists(SpotifyLibraryQuery(), 3) { chunk(raw = if (it == 0) Int.MAX_VALUE else 1, truncated = true) }
        }
        assertEquals(PlaylistScanReason.OFFSET_OVERFLOW, overflow.stats.reason)
        assertEquals(Int.MAX_VALUE, overflow.stats.rawCount)
    }

    @Test
    fun scanSanitizesParserFailuresButPropagatesCancellation() {
        val failure = assertThrows(PlaylistScanException::class.java) {
            scanPlaylists(SpotifyLibraryQuery(), 3) { offset ->
                if (offset == 0) chunk(syntheticPlaylists(1), length = 3)
                else throw IllegalArgumentException("Synthetic private metadata")
            }
        }
        assertEquals(PlaylistScanStats(1, 1, 2, 3, PlaylistScanReason.INVALID_CHUNK), failure.stats)
        assertFalse(failure.toString().contains("Synthetic private metadata"))
        assertNull(failure.cause)
        assertThrows(java.util.concurrent.CancellationException::class.java) {
            scanPlaylists(SpotifyLibraryQuery(), 1) { throw java.util.concurrent.CancellationException() }
        }
    }

    private fun syntheticPlaylists(count: Int) = List(count) { index ->
        SpotifyLibraryPlaylist(index.toString().padStart(22, '0'), "List $index", index)
    }

    private fun chunk(
        rows: List<SpotifyLibraryPlaylist> = emptyList(),
        raw: Int = rows.size,
        length: Int? = null,
        truncated: Boolean = false
    ) = PlayPlayLibraryClient.RootlistChunk(rows, raw, length, truncated)

    @Test
    fun detectsPersistedQueryNotFoundAsHashStale() {
        val stale = Json.parseToJsonElement(
            """{"errors":[{"message":"PersistedQueryNotFound","extensions":{"code":"PERSISTED_QUERY_NOT_FOUND"}}]}"""
        ).jsonObject
        val err = assertThrows(SpotifySessionException::class.java) {
            PlayPlayLibraryClient.checkPathfinderErrors(stale)
        }
        assertEquals("HASH_STALE", err.reason)

        val generic = Json.parseToJsonElement("""{"errors":[{"message":"Something failed"}]}""").jsonObject
        PlayPlayLibraryClient.checkPathfinderErrors(generic, requireNoErrors = false)
        assertThrows(IllegalArgumentException::class.java) {
            PlayPlayLibraryClient.checkPathfinderErrors(generic, requireNoErrors = true)
        }
    }

    @Test
    fun parsesAlbumUnionAndAlbumTracksWithPagination() {
        val albumId = "A".repeat(22)
        val trackId = "T".repeat(22)
        val root = Json.parseToJsonElement("""
            {
              "data": {
                "albumUnion": {
                  "uri": "spotify:album:$albumId",
                  "name": "Night LP",
                  "artists": {"items": [{"profile": {"name": "Luna"}}]},
                  "coverArt": {"sources": [{"url": "https://i.scdn.co/image/ab67616d00001e021234567890abcdef12345678", "width": 300, "height": 300}]},
                  "playability": {"playable": true},
                  "tracksV2": {
                    "totalCount": 12,
                    "items": [
                      {
                        "track": {
                          "uri": "spotify:track:$trackId",
                          "name": "Opening",
                          "artists": {"items": [{"profile": {"name": "Luna"}}]},
                          "duration": {"totalMilliseconds": 205000},
                          "playability": {"playable": true}
                        }
                      }
                    ]
                  }
                }
              }
            }
        """.trimIndent()).jsonObject

        val album = requireNotNull(PlayPlayLibraryClient.parseAlbumUnion(root))
        assertEquals(albumId, album.id)
        assertEquals("Night LP", album.name)
        assertEquals("Luna", album.artists)
        assertEquals(12, album.itemCount)
        assertEquals("https://i.scdn.co/image/ab67616d00001e021234567890abcdef12345678", album.coverUrl)

        val query = SpotifyLibraryQuery(album, offset = 0)
        val page = PlayPlayLibraryClient.parseAlbumTracksResponse(query, album, root)
        assertEquals(12, page.total)
        assertEquals(10, page.next?.offset)
        val song = page.entries.single() as SpotifyLibrarySong
        assertEquals(trackId, song.id)
        assertEquals("Opening", song.name)
        assertEquals(205000, song.durationMs)
        assertEquals(album.coverUrl, song.coverUrl)
    }

    @Test
    fun parsesSearchDesktopTracksAndAlbumsWithPaging() {
        val trackId = "K".repeat(22)
        val albumId = "M".repeat(22)
        val root = Json.parseToJsonElement("""
            {
              "data": {
                "searchV2": {
                  "tracksV2": {
                    "totalCount": 25,
                    "items": [
                      {
                        "item": {
                          "__typename": "TrackResponseWrapper",
                          "data": {
                            "uri": "spotify:track:$trackId",
                            "name": "Starlight",
                            "artists": {"items": [{"profile": {"name": "Nova"}}]},
                            "playability": {"playable": true}
                          }
                        }
                      }
                    ]
                  },
                  "albumsV2": {
                    "totalCount": 15,
                    "items": [
                      {
                        "__typename": "AlbumResponseWrapper",
                        "data": {
                          "uri": "spotify:album:$albumId",
                          "name": "Cosmos",
                          "artists": {"items": [{"profile": {"name": "Nova"}}]}
                        }
                      }
                    ]
                  }
                }
              }
            }
        """.trimIndent()).jsonObject

        val tracks = PlayPlayLibraryClient.parseSearchTracksResponse(root, offset = 0)
        assertEquals(10, tracks.nextOffset)
        assertEquals(listOf(trackId), tracks.songs.map { it.id })
        assertEquals("Starlight", tracks.songs.single().name)

        val albums = PlayPlayLibraryClient.parseSearchAlbumsResponse(root, offset = 0)
        assertEquals(10, albums.nextOffset)
        assertEquals(listOf(albumId), albums.albums.map { it.id })
        assertEquals("Cosmos", albums.albums.single().name)
    }

    @Test
    fun parsesEditablePlaylistsWithCuratesAndSkipsFolders() {
        val p1 = "P".repeat(22)
        val p2 = "Q".repeat(22)
        val root = Json.parseToJsonElement("""
            {
              "data": {
                "me": {
                  "editablePlaylists": {
                    "totalCount": 25,
                    "items": [
                      {
                        "curates": false,
                        "item": {"__typename": "LibraryFolderResponseWrapper", "data": {"uri": "spotify:folder:123"}}
                      },
                      {
                        "curates": true,
                        "item": {
                          "__typename": "PlaylistResponseWrapper",
                          "data": {
                            "uri": "spotify:playlist:$p1",
                            "name": "Favorited Mix",
                            "content": {"totalCount": 14}
                          }
                        }
                      },
                      {
                        "curates": false,
                        "item": {
                          "__typename": "PlaylistResponseWrapper",
                          "data": {
                            "uri": "spotify:playlist:$p2",
                            "name": "Roadtrip"
                          }
                        }
                      }
                    ]
                  }
                }
              }
            }
        """.trimIndent()).jsonObject

        val page = PlayPlayLibraryClient.parseEditablePlaylistsResponse(root, offset = 0)
        assertEquals(listOf(p1, p2), page.playlists.map { it.id })
        assertEquals(setOf(p1), page.alreadyInIds)
        assertEquals(20, page.nextOffset)
    }
}

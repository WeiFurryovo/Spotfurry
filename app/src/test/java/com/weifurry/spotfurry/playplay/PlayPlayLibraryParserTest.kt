package com.weifurry.spotfurry.playplay

import com.weifurry.spotfurry.data.spotify.SpotifyLibraryPlaylist
import com.weifurry.spotfurry.data.spotify.SpotifyLibraryQuery
import com.weifurry.spotfurry.data.spotify.SpotifyLibrarySong
import com.weifurry.spotfurry.data.spotify.SpotifyLibrarySource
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
}

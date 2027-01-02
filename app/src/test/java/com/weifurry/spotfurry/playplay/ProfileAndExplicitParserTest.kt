package com.weifurry.spotfurry.playplay

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.*
import org.junit.Test

class ProfileAndExplicitParserTest {
    private val avatar = "https://i.scdn.co/image/${"a".repeat(40)}"

    @Test
    fun parsesDisplayNameAndAvatarFromProfileAttributes() {
        val payload = Json.parseToJsonElement(
            """
            {
              "data": {
                "me": {
                  "profile": {
                    "username": "weifurry_user",
                    "name": "魏Furry",
                    "avatar": {
                      "sources": [
                        {"url": "$avatar", "width": 300, "height": 300}
                      ]
                    }
                  }
                }
              }
            }
            """.trimIndent()
        ).jsonObject

        val parsed = requireNotNull(PlayPlayLibraryClient.parseProfileAttributes(payload))
        assertEquals("weifurry_user", parsed.username)
        assertEquals("魏Furry", parsed.displayName)
        assertEquals(avatar, parsed.avatarUrl)
    }

    @Test
    fun fallsBackToUsernameAndDropsUntrustedAvatarUrl() {
        val payload = Json.parseToJsonElement(
            """
            {
              "data": {
                "me": {
                  "profile": {
                    "username": "weifurry_user",
                    "name": "   ",
                    "avatar": {
                      "sources": [
                        {"url": "https://evil.example/avatar.png", "width": 300, "height": 300}
                      ]
                    }
                  }
                }
              }
            }
            """.trimIndent()
        ).jsonObject

        val parsed = requireNotNull(PlayPlayLibraryClient.parseProfileAttributes(payload))
        assertEquals("weifurry_user", parsed.displayName)
        assertNull(parsed.avatarUrl)
    }

    @Test
    fun parsesExplicitContentRatingFromPathfinderTrack() {
        val explicitTrack = Json.parseToJsonElement(
            """
            {
              "uri": "spotify:track:${"1".repeat(22)}",
              "name": "NEW MAGIC WAND",
              "contentRating": {"label": "EXPLICIT"},
              "artists": {"items": [{"profile": {"name": "Tyler, The Creator"}}]},
              "playability": {"playable": true}
            }
            """.trimIndent()
        ).jsonObject
        val cleanTrack = Json.parseToJsonElement(
            """
            {
              "uri": "spotify:track:${"2".repeat(22)}",
              "name": "EARFQUAKE",
              "contentRating": {"label": "NONE"},
              "artists": {"items": [{"profile": {"name": "Tyler, The Creator"}}]},
              "playability": {"playable": true}
            }
            """.trimIndent()
        ).jsonObject

        assertTrue(requireNotNull(PlayPlayLibraryClient.parsePathfinderTrack(explicitTrack)).explicit)
        assertFalse(requireNotNull(PlayPlayLibraryClient.parsePathfinderTrack(cleanTrack)).explicit)
    }
}

package com.weifurry.spotfurry.connect

import com.weifurry.spotfurry.presentation.model.RepeatMode
import com.weifurry.spotfurry.presentation.player.RemoteCommand
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class ConnectRequestsTest {
    private val observer = "hobs_" + "0123456789abcdefabcd".repeat(2)
    private val target = "LivingRoom_1.speaker-2~A"
    private val uri = "spotify:track:0123456789AbCdEfGhIjKl"
    private val playerPath = "/connect-state/v1/player/command/from/$observer/to/$target"

    @Test
    fun registrationRequestsStateWithoutBecomingAPlayer() {
        val register = ConnectRequests.register(observer)
        assertEquals("PUT", register.method)
        assertEquals("/connect-state/v1/devices/$observer", register.path)
        assertBody(register, """
            {
              "member_type": "CONNECT_STATE",
              "device": {"device_info": {"capabilities": {
                "hidden": true, "can_be_player": false, "needs_full_player_state": true
              }}}
            }
        """)
        val unregister = ConnectRequests.unregister(observer)
        assertEquals("DELETE", unregister.method)
        assertEquals(register.path, unregister.path)
        assertNull(unregister.body)
    }

    @Test
    fun transportUsesExplicitEndpointsAndNoExtraOptions() {
        mapOf(
            RemoteCommand.Play(false) to "pause",
            RemoteCommand.Play(true) to "resume",
            RemoteCommand.Previous to "skip_prev",
            RemoteCommand.Next to "skip_next"
        ).forEach { (action, endpoint) ->
            assertPlayer(ConnectRequests.command(observer, target, action), """{"endpoint":"$endpoint"}""")
        }
    }

    @Test
    fun shuffleUsesBooleanValues() {
        for (enabled in listOf(true, false)) {
            val request = ConnectRequests.command(observer, target, RemoteCommand.Shuffle(enabled))
            assertPlayer(request, """{"endpoint":"set_shuffling_context","value":$enabled}""")
        }
    }

    @Test
    fun repeatAlwaysSetsBothFlags() {
        for ((mode, context, track) in listOf(
            Triple(RepeatMode.Off, false, false),
            Triple(RepeatMode.Queue, true, false),
            Triple(RepeatMode.Track, true, true)
        )) {
            val request = ConnectRequests.command(observer, target, RemoteCommand.Repeat(mode))
            assertPlayer(request, """
                {"endpoint":"set_options","repeating_context":$context,"repeating_track":$track}
            """)
        }
    }

    @Test
    fun volumeUsesItsOwnRouteAndRoundsClampedPercentages() {
        mapOf(
            Int.MIN_VALUE to 0, 0 to 0, 1 to 655, 25 to 16_384,
            50 to 32_768, 99 to 64_880, 100 to 65_535, Int.MAX_VALUE to 65_535
        ).forEach { (percent, level) ->
            val request = ConnectRequests.command(observer, target, RemoteCommand.Volume(percent))
            assertEquals("PUT", request.method)
            assertEquals("/connect-state/v1/connect/volume/from/$observer/to/$target", request.path)
            assertBody(request, """{"volume":$level}""")
        }
    }

    @Test
    fun playSelectsOneTrackWithoutOverridingPlayerSettings() {
        val request = ConnectRequests.play(observer, target, uri)
        assertPlayer(request, """
            {
              "endpoint":"play",
              "context":{
                "uri":"", "url":"", "metadata":{},
                "pages":[{"tracks":[{"uri":"$uri"}]}]
              },
              "play_origin":{},
              "options":{
                "license":"on-demand",
                "skip_to":{"track_uri":"$uri","track_index":0},
                "player_options_override":{}
              }
            }
        """)
        assertFalse(request.toString().contains(observer))
        assertFalse(request.toString().contains(target))
        assertFalse(request.toString().contains(uri))
    }

    @Test
    fun everyRouteRejectsMalformedObserverIds() {
        for (id in listOf(
            "", observer.removePrefix("hobs_"), observer.dropLast(1), observer + "0",
            observer.replace('a', 'A'), observer.dropLast(1) + "g", "$observer\n", "$observer/other"
        )) {
            assertThrows(IllegalArgumentException::class.java) { ConnectRequests.register(id) }
            assertThrows(IllegalArgumentException::class.java) { ConnectRequests.unregister(id) }
            assertThrows(IllegalArgumentException::class.java) { ConnectRequests.command(id, target, RemoteCommand.Next) }
            assertThrows(IllegalArgumentException::class.java) { ConnectRequests.play(id, target, uri) }
        }
    }

    @Test
    fun targetsMustBeSingleUnescapedDeviceSegments() {
        for (id in listOf(
            "", ".", "..", "a/b", "a\\b", "%2e%2e", "a%2Fb", "a+b", "a?b", "a#b", "a:b",
            " a", "a b", "a\n", "a\u0000", "a\u007f", "音箱", "a".repeat(257), observer
        )) {
            assertThrows(IllegalArgumentException::class.java) { ConnectRequests.command(observer, id, RemoteCommand.Next) }
            assertThrows(IllegalArgumentException::class.java) { ConnectRequests.command(observer, id, RemoteCommand.Volume(1)) }
            assertThrows(IllegalArgumentException::class.java) { ConnectRequests.play(observer, id, uri) }
        }
    }

    @Test
    fun playRequiresExactTrackUriWith22AsciiAlphanumerics() {
        for (bad in listOf(
            "", uri.substringAfterLast(':'), uri.replace(":track:", ":album:"), uri.replace(":track:", ":episode:"),
            uri.dropLast(1), uri + "0", uri.dropLast(1) + "_", uri.dropLast(1) + "é", " $uri", "$uri\n", "$uri?si=1"
        )) {
            assertThrows(IllegalArgumentException::class.java) { ConnectRequests.play(observer, target, bad) }
        }
    }

    private fun assertPlayer(request: ConnectRequest, command: String) {
        assertEquals("POST", request.method)
        assertEquals(playerPath, request.path)
        assertBody(request, """{"command":$command}""")
    }

    private fun assertBody(request: ConnectRequest, expected: String) {
        assertEquals(Json.parseToJsonElement(expected), Json.parseToJsonElement(checkNotNull(request.body)))
    }
}

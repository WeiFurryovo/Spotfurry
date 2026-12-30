package com.weifurry.spotfurry.connect

import com.weifurry.spotfurry.data.spotify.SpotifyRepeatMode
import com.weifurry.spotfurry.playback.DeviceCheck
import com.weifurry.spotfurry.playback.sameDestination
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class ConnectClusterTest {
    private val id = "a".repeat(22)
    private val next = "B".repeat(22)
    private val image = "abcdef0123".repeat(4)
    private val speaker = """{"name":" Home ","volume":"32768","capabilities":{"is_controllable":true,"volume_steps":"64"}}"""
    private val track = """{"uri":"spotify:track:$id","metadata":{"title":"Song","artist_name":"Artist"}}"""

    private fun parse(json: String) = ConnectCluster.parse(Json.parseToJsonElement(json).jsonObject)

    private fun cluster(
        active: String = "spk",
        devices: String = """"spk":$speaker""",
        player: String = """"track":$track""",
        time: String = """"server_timestamp_ms":"1700000003000""""
    ) = parse("""{$time,"active_device_id":"$active","devices":{$devices},"player_state":{$player}}""")

    @Test
    fun nestedUpdateProjectsOnlyCatalogMetadataAndSafeLinks() {
        val cluster = parse(
            """{"cluster":{
                "active_device_id":"spk","devices":{"idle":{},"spk":$speaker},
                "server_timestamp_ms":"1700000003000","timestamp":55,
                "player_state":{"is_playing":true,"duration":"60123",
                    "track":{"uri":"spotify:track:$id","metadata":{
                        "title":" Song ","artist_name":"One","artist_name:1":"Two",
                        "album_uri":"spotify:album:$next","artist_uri":"spotify:artist:$id",
                        "image_url":"spotify:image:$image"
                    }},"options":{"repeating_context":true,"repeating_track":true,"shuffling_context":true}
                }} ,"update_reason":"DEVICE_STATE_CHANGED"}"""
        )
        assertEquals(1700000003000L, cluster.timestampMs)
        assertEquals(listOf("spk", "idle"), cluster.devices.map { it.id })
        val device = cluster.devices.first()
        assertTrue(device.active && device.controllable)
        val current = requireNotNull(cluster.playback)
        assertEquals(id, current.id)
        assertEquals("Song", current.title)
        assertEquals("One / Two", current.artist)
        assertEquals(60, current.durationSeconds)
        assertEquals(50, current.volumePercent)
        assertEquals("spk", (cluster.check as DeviceCheck.Active).device.id)
        assertEquals("spk", current.target?.id)
        assertEquals("Home", current.deviceName)
        assertTrue(current.isPlaying && current.shuffleEnabled)
        assertEquals(SpotifyRepeatMode.Track, current.repeatMode)
        assertEquals("https://open.spotify.com/track/$id", current.webUrl)
        assertEquals("https://open.spotify.com/album/$next", current.albumUrl)
        assertEquals("https://open.spotify.com/artist/$id", current.artistUrl)
        assertEquals("https://i.scdn.co/image/$image", current.coverUrl)
        assertEquals("ConnectCluster", cluster.toString())
        assertEquals("ConnectDevice", device.toString())
    }

    @Test
    fun stringAndNumericPositionsUseBothClocksAndNeverAccumulateDrift() {
        val state = cluster(player = """"track":$track,"timestamp":1700000001000,"position_as_of_timestamp":"1000",
            "duration":10005,"is_playing":true,"playback_speed":1.5""")
        assertEquals(4000L, state.playback?.positionMs)
        assertEquals(5500L, state.playbackAt(1000L)?.positionMs)
        assertEquals(7000L, state.playbackAt(2000L)?.positionMs)
        assertEquals(4000L, state.playbackAt(-1L)?.positionMs)
        assertEquals(10005L, state.playbackAt(Long.MAX_VALUE)?.positionMs)
        assertEquals(1f, state.playbackAt(Long.MAX_VALUE)?.progress)
        assertEquals(4000L, state.playback?.positionMs)
    }

    @Test
    fun staleFutureOrUnknownTimeCannotOverflowOrRewind() {
        val fields = """"track":$track,"is_playing":true,"duration":"4000","position_as_of_timestamp":2000"""
        val old = cluster(player = """$fields,"timestamp":"1"""", time = """"timestamp":9223372036854775807""")
        assertEquals(Long.MAX_VALUE, old.timestampMs)
        assertEquals(4000L, old.playback?.positionMs)
        val future = cluster(player = """$fields,"timestamp":"1700000004000"""")
        assertEquals(2000L, future.playback?.positionMs)
        assertEquals(2500L, future.playbackAt(1500)?.positionMs)
        val unknown = cluster(player = fields, time = """"timestamp":"not-a-number"""")
        assertEquals(0L, unknown.timestampMs)
        assertEquals(2200L, unknown.playbackAt(200)?.positionMs)
    }

    @Test
    fun pausedAndBufferingDoNotAdvanceAndBadPositionsAreNotInvented() {
        val fields = """"track":$track,"is_playing":true,"timestamp":"1","duration":10000"""
        for (flag in listOf("is_paused", "is_buffering")) {
            val state = cluster(player = """$fields,"position_as_of_timestamp":1000,"$flag":true""")
            val current = requireNotNull(state.playback)
            assertFalse(current.isPlaying)
            assertEquals(1000L, state.playbackAt(9000)?.positionMs)
            assertEquals(0.1f, current.progress)
        }
        for (bad in listOf("-1", "null", "{}", "\"9223372036854775808\"")) {
            val state = cluster(player = """$fields,"position_as_of_timestamp":$bad""")
            assertNull(state.playbackAt(1500)?.progress)
            assertNull(state.playback?.positionMs)
        }
    }

    @Test
    fun hiddenObserversAndUnsafeIdsDoNotConsumeTheBoundOrHideALateActiveDevice() {
        val ignored = """"hide":{"capabilities":{"hidden":true}},"hobs_hidden":{},"observer":{"is_observer":true},
            "..":{},"a/b":{},"bad?id":{},"${"x".repeat(257)}":{},"malformed":[],"space here":{}"""
        val inactive = (1..40).joinToString(",") { "\"idle$it\":{}" }
        val state = cluster(devices = """$ignored,$inactive,"spk":$speaker""")
        assertEquals(32, state.devices.size)
        assertEquals("spk", state.devices.first().id)
        assertTrue(state.devices.drop(1).all { it.id.startsWith("idle") && !it.active })
        val duplicate = cluster(devices = """"spk":$speaker,$inactive,"alias":{"device_id":"spk"}""")
        assertEquals(DeviceCheck.Unconfirmed, duplicate.check)
        assertNull(duplicate.playback)
    }

    @Test
    fun neitherSingleVisibleDeviceNorConflictingFlagsAuthorizeATarget() {
        val idle = cluster(active = "", player = """"track":$track,"next_tracks":[$track]""")
        assertEquals(DeviceCheck.Inactive, idle.check)
        assertNull(idle.playback)
        assertTrue(idle.upcoming.isEmpty())
        val cases = listOf(
            cluster(active = "missing"),
            cluster(active = "hobs_observer", devices = """"hobs_observer":$speaker"""),
            cluster(devices = """"spk":{"capabilities":{"hidden":true}}"""),
            cluster(devices = """"spk":{"device_id":"other"}"""),
            cluster(devices = """"spk":$speaker,"other":{"is_active":true}"""),
            cluster(active = "../spk", devices = """"../spk":$speaker""")
        )
        for (state in cases) {
            assertEquals(DeviceCheck.Unconfirmed, state.check)
            assertNull(state.playback)
            assertTrue(state.devices.none { it.active })
        }
    }

    @Test
    fun aQuietOwnerlessTrackIsOnlyEvidenceForRegistrationNotAnObserverTarget() {
        for (flags in listOf(""""is_playing":false""", """"is_paused":true""",
            """"is_paused":true,"is_playing":true,"is_buffering":false""")) {
            val item = cluster(active = "", player = """$flags,"track":$track,"next_tracks":[$track]""")
            assertEquals(ActivationCheck.QUIET_HISTORY, item.activation)
            assertEquals(DeviceCheck.Inactive, item.check)
            assertNull(item.activeId)
            assertNull(item.forObserver().playback)
            assertTrue(item.upcoming.isEmpty())
            assertFalse(item.allowsPlay)
        }
        val missingId = parse("""{"devices":{"spk":$speaker},"player_state":{"is_paused":true,"track":$track}}""")
        assertEquals(ActivationCheck.QUIET_HISTORY, missingId.activation)
        assertNull(missingId.playback)
    }

    @Test
    fun inconsistentRecordsCannotProvideAReceiverListingEvenAfterTheVisibleDeviceLimit() {
        val many = (1..40).joinToString(",") { "\"idle$it\":{}" }
        for (entry in listOf("null", """{"device_id":"spk"}""", """{"is_active":true}""",
            """{"device_info":{"device_id":"spk"}}""")) {
            val item = cluster(active = "", devices = """"spk":$speaker,$many,"late":$entry""",
                player = """"is_paused":true,"track":$track""")
            assertEquals(ActivationCheck.CONFLICT, item.activation)
            assertNull(item.activeId)
        }
    }

    @Test
    fun missingFlagsBufferingAndRestrictionsAreNeverEvidenceOfQuietHistory() {
        fun check(fields: String) = cluster(active = "", player = """"track":$track$fields""").activation
        assertEquals(ActivationCheck.UNKNOWN_TRACK, check(""))
        assertEquals(ActivationCheck.UNKNOWN_TRACK, check(""", "is_paused":false"""))
        assertEquals(ActivationCheck.PLAYING, check(""", "is_playing":true"""))
        assertEquals(ActivationCheck.BUFFERING, check(""", "is_paused":true,"is_buffering":true"""))
        for (bad in listOf("null", "1", "\"false\"", "[]", "{}")) {
            assertEquals(ActivationCheck.INVALID_STATE, check(""", "is_paused":true,"is_playing":$bad"""))
            assertEquals(ActivationCheck.INVALID_STATE, check(""", "is_playing":false,"is_buffering":$bad"""))
        }
        for (action in listOf("remote_control", "playing", "interrupting_playback")) {
            assertEquals(ActivationCheck.BLOCKED, check(""", "is_paused":true,
                "context_restrictions":{"disallow_${action}_reasons":["blocked"]}"""))
        }
    }

    @Test
    fun newActivationCannotInheritTheLastTrackOrAuthorizeTheOldDestination() {
        val devices = """"spk":$speaker,"phone":$speaker"""
        val before = cluster(devices = devices)
        val after = cluster(active = "phone", devices = devices, player = "")
        assertFalse(sameDestination(requireNotNull(before.playback?.target), after.check))
        assertEquals("phone", (after.check as DeviceCheck.Active).device.id)
        assertNull(after.playback)
        assertTrue(after.upcoming.isEmpty())
    }

    @Test
    fun restrictedDevicesAreReadableButExposeNoTargetOrVolume() {
        val blocked = listOf(
            "{}", """{"can_play":true}""", """{"capabilities":{"is_controllable":false}}""",
            """{"can_play":false,"capabilities":{"is_controllable":true}}""",
            """{"capabilities":{"is_controllable":true,"can_be_player":false}}""",
            """{"is_restricted":true,"volume":42,"capabilities":{"is_controllable":true,"volume_steps":2}}"""
        )
        for (device in blocked) {
            val state = cluster(devices = """"spk":$device""")
            assertEquals(DeviceCheck.Restricted, state.check)
            assertFalse(state.devices.single().controllable)
            val item = requireNotNull(state.playback)
            assertEquals(id, item.id)
            assertTrue(item.restricted)
            assertNull(item.target)
            assertNull(item.volumePercent)
        }
        val remote = cluster(player = """"track":$track,"restrictions":{"disallow_remote_control_reasons":["private"]}""")
        assertEquals(DeviceCheck.Restricted, remote.check)
        assertNull(requireNotNull(remote.playback).target)
    }

    @Test
    fun actionRestrictionsAreMergedWithoutExposingServerReasons() {
        val state = cluster(player = """"track":{"uri":"spotify:track:$id","restrictions":{"disallow_seeking_reasons":["why"]}},
            "context_restrictions":{"disallow_skipping_prev_reasons":["context"]},
            "restrictions":{"disallow_skipping_next_reasons":["track"],"disallow_pausing_reasons":[],
                "disallow_toggling_shuffle_reasons":["why"],"disallow_unknown_reasons":["why"]},
            "options":{"repeating_context":true}""")
        val current = requireNotNull(state.playback)
        assertEquals(setOf("seeking", "skipping_prev", "skipping_next", "toggling_shuffle"), current.disallowed)
        assertEquals(SpotifyRepeatMode.Context, current.repeatMode)
        assertEquals("spk", current.target?.id)
    }

    @Test
    fun volumeRequiresUsableStepsAndPreservesMute() {
        fun volume(amount: Int, steps: Int, disabled: Boolean = false) = cluster(
            devices = """"spk":{"volume":$amount,"capabilities":{"volume_steps":$steps,
                "disable_volume":$disabled,"is_controllable":true}}"""
        ).playback?.volumePercent
        assertEquals(0, volume(0, 100))
        assertEquals(100, volume(65535, 100))
        assertNull(volume(65536, 100))
        assertNull(volume(-1, 100))
        assertNull(volume(200, 0))
        assertNull(volume(200, 2, disabled = true))
    }

    @Test
    fun upcomingKeepsDuplicatesAndMissingTitlesButNotHiddenAdsOrNonTracks() {
        val unnamed = """{"uri":"spotify:track:$next"}"""
        val rows = """null,7,{},$unnamed,{"uri":"spotify:episode:$id"},{"uri":"spotify:track:short"},
            {"uri":"spotify:track:$id","metadata":{"hidden":"true"}},
            {"uri":"spotify:track:$id","metadata":{"is_advertisement":true}},
            {"uri":"spotify:track:$id","provider":"ad"},$track,$track,$unnamed"""
        val upcoming = cluster(player = """"track":$track,"next_tracks":[$rows]""").upcoming
        assertEquals(listOf(next, id, id, next), upcoming.map { it.id })
        assertEquals(listOf("", "Song", "Song", ""), upcoming.map { it.name })
        val many = List(40) { track }.joinToString(",")
        val capped = cluster(player = """"track":$track,"next_tracks":[$rows,$many]""").upcoming
        assertEquals(20, capped.size)
        assertEquals(upcoming, capped.take(4))
    }

    @Test
    fun badTracksAndUntrustedImageOrEntityReferencesCannotBecomeActions() {
        for (uri in listOf("spotify:episode:$id", "spotify:local:$id", "spotify:track:${id}x", id)) {
            assertNull(cluster(player = """"track":{"uri":"$uri"}""").playback)
        }
        for (url in listOf("https://example.org/image/$image", "https://i.scdn.co/image/$image?x=1", "spotify:image:bad", "spotify:image:junk:$image")) {
            val state = cluster(player = """"track":{"uri":"spotify:track:$id","metadata":{
                "image_url":"$url","artist_uri":"spotify:album:$next","album_uri":"spotify:album:$next/path"}}""")
            val current = requireNotNull(state.playback)
            assertNull(current.coverUrl)
            assertNull(current.artistUrl)
            assertNull(current.albumUrl)
        }
    }

    @Test
    fun malformedEnvelopesAreNotSuccessfulEmptyDeviceChecks() {
        for (body in listOf(
            "{}", """{"error":"bad","devices":{}}""", """{"cluster":[],"devices":{}}""",
            """{"cluster":{"devices":null}}""", """{"devices":[]}""", """{"devices":{},"player_state":1}"""
        )) assertThrows(IllegalArgumentException::class.java) { parse(body) }
        val empty = parse("""{"devices":{}}""")
        assertEquals(DeviceCheck.Inactive, empty.check)
        assertEquals(0L, empty.timestampMs)
        assertNull(empty.playback)
    }
}

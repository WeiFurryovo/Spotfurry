package com.weifurry.spotfurry.connect

import com.weifurry.spotfurry.data.spotify.SpotifyLibrarySong
import com.weifurry.spotfurry.data.spotify.SpotifyRepeatMode
import com.weifurry.spotfurry.playback.DeviceCheck
import com.weifurry.spotfurry.playback.WatchPhase
import com.weifurry.spotfurry.playplay.PlayPlayConstants
import com.weifurry.spotfurry.presentation.model.RepeatMode
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class ReceiverStateTest {
    private val now = 1_770_000_003_210L
    private val start = now - 3_210L
    private val id = "a012345678".repeat(4)
    private val image = "123456789b".repeat(4)
    private val receiver = ReceiverDevice(id, " Watch\n 3 ")
    private val song = SpotifyLibrarySong("A1".repeat(11), "Song", "Artist", true, "https://i.scdn.co/image/$image", 123_000)
    private val state = ReceiverState(42L, song, WatchPhase.PLAYING, 3_210L, 123_456L)

    private fun ConnectRequest.bodyJson(): JsonObject {
        assertEquals("PUT", method)
        assertEquals("/connect-state/v1/devices/$id", path)
        val json = receiverJson()
        assertFalse("command" in json)
        assertEquals(JsonPrimitive("CONNECT_STATE"), json["member_type"])
        return json
    }

    private fun publish(value: ReceiverState = state) = receiver.publish(value, now, start).bodyJson()
    private fun JsonObject.obj(key: String) = getValue(key).jsonObject
    private fun JsonObject.number(key: String) = getValue(key).jsonPrimitive.long
    private val JsonObject.player get() = obj("device").obj("player_state")

    // Simulate the service projecting device_info and the active player into a controller's cluster.
    private fun cluster(body: JsonObject): ConnectCluster {
        val device = body.obj("device")
        return ConnectCluster.parse(buildJsonObject {
            put("server_timestamp_ms", now)
            putJsonObject("devices") { put(id, device.obj("device_info")) }
            if (body["is_active"] == JsonPrimitive(true)) put("active_device_id", id)
            device["player_state"]?.let { put("player_state", it) }
        })
    }

    @Test
    fun registrationCarriesFlutifyDeviceInfoAndIdleSystemInitiatedPlayer() {
        val body = receiver.register(now).bodyJson()
        assertEquals(JsonPrimitive("NEW_DEVICE"), body["put_state_reason"])
        assertEquals(JsonPrimitive(false), body["is_active"])
        assertEquals(now, body.number("client_side_timestamp"))
        assertEquals(JsonNull, body["started_playing_at"])
        assertEquals(JsonNull, body["has_been_playing_for_ms"])

        val info = body.obj("device").obj("device_info")
        assertEquals(JsonPrimitive(true), info["can_play"])
        assertEquals(JsonPrimitive(65535), info["volume"])
        assertEquals(JsonPrimitive("Watch 3"), info["name"])
        assertEquals(JsonPrimitive("SMARTWATCH"), info["device_type"])
        assertEquals(JsonPrimitive(id), info["device_id"])
        assertEquals(JsonPrimitive("3.2.6"), info["spirc_version"])
        assertEquals(JsonPrimitive(PlayPlayConstants.DESKTOP_VERSION), info["client_version"])
        assertEquals(JsonPrimitive(PlayPlayConstants.SPOTIFY_CLIENT_ID), info["client_id"])

        val caps = info.obj("capabilities")
        assertEquals(JsonPrimitive(true), caps["can_be_player"])
        assertEquals(JsonPrimitive(true), caps["gaia_eq_connect_id"])
        assertEquals(JsonPrimitive(true), caps["is_observable"])
        assertEquals(JsonPrimitive(true), caps["is_controllable"])
        assertEquals(JsonPrimitive(true), caps["command_acks"])
        assertEquals(JsonPrimitive(true), caps["supports_playlist_v2"])
        assertEquals(JsonPrimitive(true), caps["supports_gzip_pushes"])
        assertEquals(JsonPrimitive(true), caps["disable_volume"])
        assertEquals(JsonPrimitive(0), caps["volume_steps"])
        assertEquals(JsonPrimitive(false), caps["hidden"])
        assertEquals(JsonPrimitive(false), caps["supports_transfer_command"])
        assertEquals(JsonPrimitive(4), caps["supported_audio_quality"])

        val idlePlayer = body.player
        assertEquals(JsonPrimitive(true), idlePlayer["is_system_initiated"])
        assertEquals(JsonNull, idlePlayer["track"])
        assertEquals(JsonPrimitive(false), idlePlayer["is_playing"])
        assertEquals(JsonPrimitive(queueRevision(emptyList())), idlePlayer["queue_revision"])

        val idle = cluster(body)
        assertEquals(DeviceCheck.Inactive, idle.check)
        assertFalse(idle.devices.single().active)
        assertNull(idle.playback)

        val delete = receiver.unregister()
        assertEquals("DELETE", delete.method)
        assertEquals("/connect-state/v1/devices/$id", delete.path)
        assertNull(delete.body)
    }

    @Test
    fun malformedIdsAndUnplayableCurrentItemsAreRejectedWithoutExposingThePayload() {
        for (bad in listOf("", id.uppercase(), "hobs_$id", id.drop(1), id + "1", "$id\n", "../$id", "g".repeat(40))) {
            assertThrows(IllegalArgumentException::class.java) { ReceiverDevice(bad, "Watch") }
        }
        for (bad in listOf("short", "spotify:track:${song.id}", "_".repeat(22), "音".repeat(22))) {
            assertThrows(IllegalArgumentException::class.java) { publish(state.copy(song = song.copy(id = bad))) }
        }
        assertThrows(IllegalArgumentException::class.java) { publish(state.copy(song = song.copy(playable = false))) }
        assertEquals("ReceiverState", state.toString())
        assertEquals("ReceiverDevice", receiver.toString())
        val text = receiver.publish(state, now, start).toString()
        assertFalse(text.contains(id) || text.contains(song.id))
    }

    @Test
    fun playingRoundTripsAsAnActiveControllableWatchWithMillisecondProgress() {
        val body = publish(state.copy(shuffle = true, repeat = RepeatMode.Track))
        assertEquals(JsonPrimitive("PLAYER_STATE_CHANGED"), body["put_state_reason"])
        assertEquals(JsonPrimitive(true), body["is_active"])
        assertEquals(now, body.number("client_side_timestamp"))
        assertEquals(start, body.number("started_playing_at"))
        assertEquals(3_210L, body.number("has_been_playing_for_ms"))
        val player = body.player
        val trackUri = "spotify:track:${song.id}"
        assertEquals(now, player.number("timestamp"))
        assertEquals(JsonPrimitive(trackUri), player["context_uri"])
        assertEquals(JsonPrimitive("context://$trackUri"), player["context_url"])
        assertEquals(123_456L, player.number("duration"))
        assertEquals(3_210L, player.number("position_as_of_timestamp"))
        assertEquals(JsonPrimitive(1.0), player["playback_speed"])
        assertEquals(JsonPrimitive(true), player["is_playing"])
        assertEquals(JsonPrimitive(false), player["is_paused"])
        assertEquals(JsonPrimitive(false), player["is_buffering"])
        assertEquals(JsonPrimitive(false), player["is_system_initiated"])
        assertEquals(Json.parseToJsonElement("""{
            "uri":"$trackUri","uid":"c0","provider":"context",
            "metadata":{"context_uri":"$trackUri","entity_uri":"$trackUri",
                "title":"Song","artist_name":"Artist","image_url":"spotify:image:$image"}
        }"""), player["track"])
        val view = cluster(body)
        val current = requireNotNull(view.playback)
        assertEquals(id, (view.check as DeviceCheck.Active).device.id)
        assertEquals(id, current.target?.id)
        assertEquals("Watch 3", current.deviceName)
        assertEquals(song.id, current.id)
        assertEquals(song.coverUrl, current.coverUrl)
        assertTrue(current.isPlaying && current.shuffleEnabled)
        assertEquals(SpotifyRepeatMode.Track, current.repeatMode)
        assertEquals(3_710L, view.playbackAt(500L)?.positionMs)
        assertNull(current.volumePercent)
        assertFalse(view.allowsPlay)
    }

    @Test
    fun pausedAndWaitingBothFreezeButOnlyPauseIsExplicitlyResumable() {
        for (phase in listOf(WatchPhase.PAUSED, WatchPhase.WAITING)) {
            val body = publish(state.copy(phase = phase))
            val paused = phase == WatchPhase.PAUSED
            assertEquals(JsonPrimitive(true), body.player["is_playing"])
            assertEquals(JsonPrimitive(paused), body.player["is_paused"])
            assertEquals(JsonPrimitive(!paused), body.player["is_buffering"])
            assertEquals(JsonPrimitive(0.0), body.player["playback_speed"])
            val view = cluster(body)
            assertEquals(paused, view.explicitlyPaused)
            assertFalse(requireNotNull(view.playback).isPlaying)
            assertEquals(3_210L, view.playbackAt(5_000L)?.positionMs)
            assertEquals(!paused, "resuming" in requireNotNull(view.playback).disallowed)
        }
    }

    @Test
    fun messageNumbersAdvanceAndReplayOfTheSameCatalogTrackGetsANewPlaybackId() {
        val registration = receiver.register(start).bodyJson()
        val first = publish()
        val paused = publish(state.copy(phase = WatchPhase.PAUSED))
        val replay = publish(state.copy(session = 43L))
        assertEquals(listOf(1L, 2L, 3L, 4L), listOf(registration, first, paused, replay).map { it.number("message_id") })
        assertTrue(first.player.getValue("session_id").jsonPrimitive.content.isNotBlank())
        assertEquals(first.player["session_id"], replay.player["session_id"])
        assertEquals(first.player["playback_id"], paused.player["playback_id"])
        assertNotEquals(first.player["playback_id"], replay.player["playback_id"])
        val other = ReceiverDevice(id, "Watch").publish(state, now, start).bodyJson()
        assertNotEquals(first.player["session_id"], other.player["session_id"])
    }

    @Test
    fun commandReceiptsArePairedValidatedAndNeverReused() {
        val sender = "hobs_" + "b".repeat(40)
        fun ack(from: String?, number: Long?) = receiver.publish(state, now, start, from, number).bodyJson()
        val valid = ack(sender, 4_294_967_295L)
        assertEquals(JsonPrimitive(sender), valid["last_command_sent_by_device_id"])
        assertEquals(4_294_967_295L, valid.number("last_command_message_id"))
        for (body in listOf(publish(), ack(sender, null), ack(null, 1L), ack(id, 1L), ack("../bad", 2L),
            ack("name@example.org", 3L), ack("x".repeat(257), 1L), ack(sender, -1L), ack(sender, 4_294_967_296L))) {
            assertEquals(JsonNull, body["last_command_sent_by_device_id"])
            assertEquals(JsonNull, body["last_command_message_id"])
        }
    }

    @Test
    fun restrictionsFollowQueueAvailabilityWithoutConfusingBusyWithBuffering() {
        val ready = state.copy(canPrevious = true, canNext = true)
        fun blocked(value: ReceiverState) = requireNotNull(cluster(publish(value)).playback).disallowed
        val unsupported = setOf("seeking", "playing", "interrupting_playback")
        assertTrue(blocked(ready).containsAll(unsupported))
        assertFalse(blocked(ready).any { it.startsWith("skipping_") || it.startsWith("toggling_") || it == "pausing" })
        assertEquals(setOf("skipping_prev"), blocked(ready.copy(canPrevious = false)) - blocked(ready))
        assertEquals(setOf("skipping_next"), blocked(ready.copy(canNext = false)) - blocked(ready))
        val busy = requireNotNull(cluster(publish(ready.copy(busy = true))).playback)
        assertTrue(busy.isPlaying)
        assertTrue(busy.disallowed.containsAll(listOf("skipping_prev", "skipping_next", "toggling_shuffle",
            "toggling_repeat_context", "toggling_repeat_track")))
    }

    @Test
    fun repeatOptionsMatchTheWatchQueue() {
        for (mode in listOf(RepeatMode.Off, RepeatMode.Queue, RepeatMode.Track)) {
            val options = publish(state.copy(repeat = mode)).player.obj("options")
            assertEquals(JsonPrimitive(false), options["shuffling_context"])
            assertEquals(JsonPrimitive(mode != RepeatMode.Off), options["repeating_context"])
            assertEquals(JsonPrimitive(mode == RepeatMode.Track), options["repeating_track"])
        }
    }

    @Test
    fun upcomingIsBoundedAssignsUniqueUidsAndChangesQueueRevision() {
        val next = song.copy(id = "B".repeat(22), coverUrl = "https://untrusted.example/cover")
        val rows = listOf(song.copy(playable = false, name = "Unavailable"), next, next) +
            (1..12).map { song.copy(id = it.toString().padStart(22, '0')) }
        val body = publish(state.copy(upcoming = rows))
        val nextArray = body.player.getValue("next_tracks").jsonArray
        assertEquals(8, nextArray.size)
        assertEquals((1..8).map { "c$it" }, nextArray.map { it.jsonObject.getValue("uid").jsonPrimitive.content })
        assertNotEquals(queueRevision(emptyList()), body.player.getValue("queue_revision").jsonPrimitive.content)
        val upcoming = cluster(body).upcoming
        assertEquals(rows.drop(1).take(8).map { it.id }, upcoming.map { it.id })
        assertNull(upcoming.first().coverUrl)
        assertFalse(body.toString().contains("Unavailable") || body.toString().contains("untrusted"))
    }

    @Test
    fun unknownMediaDurationUsesCatalogFallbackAndPositionsAreBounded() {
        val end = publish(state.copy(durationMs = Long.MIN_VALUE, positionMs = Long.MAX_VALUE)).player
        assertEquals(123_000L, end.number("duration"))
        assertEquals(123_000L, end.number("position_as_of_timestamp"))
        val unknown = state.copy(song = song.copy(durationMs = null), durationMs = 0L, positionMs = -1L)
        assertEquals(0L, publish(unknown).player.number("position_as_of_timestamp"))
        assertNull(cluster(publish(unknown)).playback?.progress)
    }

    @Test
    fun labelsAreBoundedAndLocationsAccountsAndUnvalidatedArtNeverEnterMetadata() {
        assertEquals("Spotfurry", ReceiverDevice(id, "\n\u0000 ").name)
        assertEquals("x".repeat(63), ReceiverDevice(id, "x".repeat(63) + "🎧").name)
        val longTitle = song.copy(name = "\u202e\n" + "曲".repeat(400))
        assertEquals("曲".repeat(254), cluster(publish(state.copy(song = longTitle))).playback?.title)
        val uri = "spotify:track:${song.id}"
        for (unsafe in listOf("/storage/private.mp3", "recording.flac", "content://private", "https://untrusted.example")) {
            val bad = song.copy(name = unsafe, artists = "person@example.org", coverUrl = song.coverUrl + "?secret=1")
            val body = publish(state.copy(song = bad, upcoming = listOf(bad)))
            val metadata = body.player.obj("track").obj("metadata")
            assertEquals(Json.parseToJsonElement("""{"context_uri":"$uri","entity_uri":"$uri","title":"","artist_name":""}"""), metadata)
            assertFalse(listOf(unsafe, "example.org", "secret").any { body.toString().contains(it) })
        }
    }
}

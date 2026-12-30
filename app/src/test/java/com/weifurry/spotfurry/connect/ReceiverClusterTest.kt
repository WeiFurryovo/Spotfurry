package com.weifurry.spotfurry.connect

import com.weifurry.spotfurry.data.spotify.SpotifySessionException
import com.weifurry.spotfurry.playback.DeviceCheck
import java.util.Base64
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Test

class ReceiverClusterTest {
    // Synthetic protoc --encode=spotify.connectstate.Cluster fixtures; independent of our serializers.
    // Each active fixture has a single controllable watch, track B*22 and playback ID 'instance'.
    private fun bytes(value: String) = Base64.getDecoder().decode(value)
    private val echo = bytes("EgR3ZWFyGjQ6Jgokc3BvdGlmeTp0cmFjazpCQkJCQkJCQkJCQkJCQkJCQkJCQkJCQghpbnN0YW5jZWABIh8KBHdlYXISFwgBGgRUZXN0IgUQAYABATgNUgR3ZWFySNzT4uHBMw==")
    private val idle = bytes("Ig4KBHdlYXISBlIEd2Vhckjc0+LhwTM=")

    private fun read(body: ByteArray, mime: String = "application/x-protobuf", active: Boolean = true,
                     receiver: Boolean = true) = Response.Builder().request(Request.Builder()
        .url("https://example.invalid/").build()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
        .header("Content-Type", mime).body(body.toResponseBody()).build()
        .use { readRegistration(it, allowEmpty = receiver, activeUpdate = active) }

    @Test fun binaryResponsePreservesAttributionInstanceAndVersion() {
        for (mime in listOf("application/x-protobuf", "application/protobuf; charset=binary", "application/octet-stream")) {
            val cluster = requireNotNull(read(echo, mime))
            assertEquals(1770000001500L, cluster.timestampMs)
            assertEquals("wear", (cluster.check as DeviceCheck.Active).device.id)
            assertEquals("wear", cluster.activeId)
            assertEquals("B".repeat(22), cluster.playback?.id)
            assertEquals("instance", cluster.playbackId)
        }
    }

    @Test fun explicitAckAndInactiveRepliesNeverGrantControl() {
        assertNull(read(byteArrayOf()))
        assertEquals(DeviceCheck.Inactive, read(idle)?.check)
        assertEquals(DeviceCheck.Inactive, read("""{"devices":{}}""".encodeToByteArray(), "application/json")?.check)
        assertThrows(SpotifySessionException::class.java) { read(echo, active = false) }
        assertThrows(SpotifySessionException::class.java) { read(echo, receiver = false) }
        assertThrows(SpotifySessionException::class.java) { read(echo, "application/json") }
    }

    @Test fun malformedAmbiguousAndOversizedDataAreNeitherSuccessNorRetryableNetworkErrors() {
        for (body in listOf(echo.copyOf(echo.size - 1), echo + idle, echo + echo.copyOf(6),
            byteArrayOf(18, 1, 65), byteArrayOf(0, 1), "{}".encodeToByteArray(), ByteArray(262145))) {
            val error = assertThrows(SpotifySessionException::class.java) { read(body) }
            assertEquals("DATA", error.reason)
        }
    }

    @Test fun localOnlyAndRemoteControlRestrictionsSurviveTheProjection() {
        // Device restrict_to_local; player, track and context disallow_remote_control_reasons.
        for (encoded in listOf(
            "EgR3ZWFyGjQ6Jgokc3BvdGlmeTp0cmFjazpCQkJCQkJCQkJCQkJCQkJCQkJCQkJCQghpbnN0YW5jZWABIiEKBHdlYXISGQgBGgRUZXN0IgcQARgBgAEBOA1SBHdlYXJI3NPi4cEz",
            "EgR3ZWFyGj06Jgokc3BvdGlmeTp0cmFjazpCQkJCQkJCQkJCQkJCQkJCQkJCQkJCQghpbnN0YW5jZWABigEGcgRkZW55Ih8KBHdlYXISFwgBGgRUZXN0IgUQAYABATgNUgR3ZWFySNzT4uHBMw==",
            "EgR3ZWFyGjw6Lgokc3BvdGlmeTp0cmFjazpCQkJCQkJCQkJCQkJCQkJCQkJCQkJCOgZyBGRlbnlCCGluc3RhbmNlYAEiHwoEd2VhchIXCAEaBFRlc3QiBRABgAEBOA1SBHdlYXJI3NPi4cEz",
            "EgR3ZWFyGjwiBnIEZGVueTomCiRzcG90aWZ5OnRyYWNrOkJCQkJCQkJCQkJCQkJCQkJCQkJCQkJCCGluc3RhbmNlYAEiHwoEd2VhchIXCAEaBFRlc3QiBRABgAEBOA1SBHdlYXJI3NPi4cEz"
        )) assertEquals(DeviceCheck.Restricted, read(bytes(encoded))?.check)
        val ad = bytes("EgR3ZWFyGkM6NQokc3BvdGlmeTp0cmFjazpCQkJCQkJCQkJCQkJCQkJCQkJCQkJCGg0KBWlzX2FkEgR0cnVlQghpbnN0YW5jZWABIh8KBHdlYXISFwgBGgRUZXN0IgUQAYABATgNUgR3ZWFySNzT4uHBMw==")
        assertNull(requireNotNull(read(ad)).playback)
    }
}

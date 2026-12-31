@file:OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)

package com.weifurry.spotfurry.connect

import com.weifurry.spotfurry.data.spotify.SpotifyLibrarySong
import com.weifurry.spotfurry.playback.WatchPhase
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.protobuf.ProtoBuf
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.*
import org.junit.Test

private val wireJson = Json { encodeDefaults = true }

/** Drive the fake cluster from the actual HTTP entity, not a parallel local snapshot. */
internal fun ConnectRequest.receiverJson(): JsonObject {
    val entity = requireNotNull(wireBody())
    val bytes = Buffer().also { entity.writeTo(it) }.readByteArray()
    assertEquals(bytes.size.toLong(), entity.contentLength())
    assertTrue(entity.isOneShot())
    return when (entity.contentType().toString()) {
        "application/json" -> Json.parseToJsonElement(bytes.decodeToString()).jsonObject
        "application/x-protobuf" -> {
            val value = ProtoBuf.decodeFromByteArray(ReceiverPut.serializer(), bytes)
            wireJson.encodeToJsonElement(ReceiverPut.serializer(), value).jsonObject
        }
        else -> error("Unexpected receiver format")
    }
}

class ReceiverWireTest {
    private val id = "a".repeat(40)
    private val device = ReceiverDevice(id, "Wear")
    private val song = SpotifyLibrarySong("B".repeat(22), "测试 🎧", "Artist", true)
    private val playing = ReceiverState(12, song, WatchPhase.PLAYING, 1500, 90000, upcoming = listOf(song, song))

    private fun rejection(bytes: ByteArray) = Response.Builder().request(Request.Builder()
        .url("https://example.invalid/").build()).protocol(Protocol.HTTP_1_1).code(400).message("Bad Request")
        .body(bytes.toResponseBody()).build().use { it.uploadRejection() }

    @Test fun uploadDiagnosticsOnlyExposeFixedCategories() {
        val raw = """{"error":{"message":"invalid device.player_state.playback_id private-value"}}"""
        val rejected = rejection(raw.encodeToByteArray())
        assertEquals(UploadHint.INSTANCE, rejected.hint)
        assertNull(rejected.message)
        assertNull(rejected.cause)
        assertFalse(rejected.toString().contains("private-value"))
        assertEquals(UploadHint.TIME, rejection("""{"field":"started_playing_at"}""".encodeToByteArray()).hint)
        for (bad in listOf("", "track", "{}", """{"ignored":"playback_id"}""", """{"message":"private-value"}""",
            raw + " ".repeat(4096), "[".repeat(2048))) assertNull(rejection(bad.encodeToByteArray()).hint)
        assertNull(rejection(byteArrayOf(0xff.toByte())).hint)
    }

    @Test fun registrationAndActiveUpdatesBothUseProtobufAndLifecycleRoutesWork() {
        val register = device.register(1000)
        assertNotNull(register.playerBytes)
        assertNull(register.body)
        assertEquals("application/x-protobuf", register.accept)
        assertEquals("application/x-protobuf", register.wireBody()?.contentType().toString())
        assertTrue(requireNotNull(register.wireBody()).isOneShot())

        val update = device.publish(playing, 2500, 1000)
        assertEquals(register.path, update.path)
        assertNotNull(update.playerBytes)
        assertNull(update.body)
        assertEquals("application/x-protobuf", update.accept)
        assertEquals("application/x-protobuf", update.wireBody()?.contentType().toString())
        assertTrue(requireNotNull(update.wireBody()).isOneShot())

        val inactive = device.deactivate()
        assertEquals("PUT", inactive.method)
        assertEquals("/connect-state/v1/devices/$id/inactive?notify=false", inactive.path)
        assertTrue(ReceiverDevice.matchesInactive(inactive.path))
        assertEquals(0L, requireNotNull(inactive.wireBody()).contentLength())

        val delete = device.unregister()
        assertEquals("DELETE", delete.method)
        assertEquals("/connect-state/v1/devices/$id", delete.path)
        assertNull(delete.wireBody())
    }

    @Test fun binaryPayloadCannotBeMixedWithJsonOrSentToObserverAndCommandRoutes() {
        val bytes = requireNotNull(device.publish(playing, 2500, 1000).playerBytes)
        val path = device.register(0).path
        assertThrows(IllegalArgumentException::class.java) { ConnectRequest("PUT", path, "{}", bytes) }
        assertThrows(IllegalArgumentException::class.java) { ConnectRequest("DELETE", path, null, bytes) }
        assertThrows(IllegalArgumentException::class.java) { ConnectRequest("PUT", "/connect-state/v1/devices/hobs_$id", null, bytes) }
        assertThrows(IllegalArgumentException::class.java) { ConnectRequest("POST", "/connect-state/v1/player/command/", null, bytes) }
        for (route in listOf("$path/$id", "$path?x=1", "$path/..", path.dropLast(1), id)) {
            assertThrows(IllegalArgumentException::class.java) { ConnectRequest("PUT", route, null, bytes) }
        }
    }
}

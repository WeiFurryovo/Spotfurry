package com.weifurry.spotfurry.connect

import java.io.ByteArrayOutputStream
import java.util.Base64
import java.util.zip.GZIPOutputStream
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

class DealerFrameTest {
    private val connections = "hm://pusher/v1/connections/fixture"
    private val cluster = "hm://connect-state/v1/cluster"
    private val limit = 1024 * 1024

    @Test fun recognizesHeartbeatsOnlyByStringType() {
        assertSame(DealerFrame.Pong, DealerFrame.decode("""{"type":"pong"}"""))
        assertSame(DealerFrame.Ping, DealerFrame.decode("""{"type":"ping"}"""))
        for (input in listOf("", "ping", "null", "[]", "{}", "{", """{"type":ping}""", """{"type":["pong"]}""")) {
            assertNull(DealerFrame.decode(input))
        }
    }

    @Test fun readsOnlyTheConnectionHeaderFromTheHandshake() {
        val header = """{"sPoTiFy-Connection-ID":"fixture-id+/="}"""
        val hello = DealerFrame.decode(message(connections, header)) as DealerFrame.Hello
        assertEquals("fixture-id+/=", hello.connectionId)
        assertFalse(hello.toString().contains(hello.connectionId))
        assertNull(DealerFrame.decode(message(connections)))
        assertNull(DealerFrame.decode(message("$connections\\r\\n", header)))
        assertNull(DealerFrame.decode(message("hm://pusher/v1/connections", header)))
        assertNull(DealerFrame.decode(message("hm://other/v1/connections/fixture", header)))
        assertNull(DealerFrame.decode(message(connections, header, type = "request")))
        assertNull(DealerFrame.decode(message(cluster, header)))
    }

    @Test fun rejectsInvalidAndAmbiguousHeaderValues() {
        for (id in listOf("", " ", "id\r\nX-Extra: value", "id\t", "id\u0000", "id\u007f", "id\u2028", "x".repeat(4097))) {
            val header = """{"Spotify-Connection-Id":${JsonPrimitive(id)}}"""
            assertNull(DealerFrame.decode(message(connections, header)))
        }
        for (value in listOf("1", "null", "true", "{}", "[]")) {
            assertNull(DealerFrame.decode(message(connections, """{"Spotify-Connection-Id":$value}""")))
        }
        val conflict = """{"Spotify-Connection-Id":"first","spotify-connection-id":"second"}"""
        assertNull(DealerFrame.decode(message(connections, conflict)))
    }

    @Test fun preservesFirstObjectBareOrWrappedWithoutLoggingIt() {
        val bare = """{"active_device_id":"fixture-id","flags":[true,false,null,0,-1.3e+4]}"""
        val wrapped = """{"cluster":$bare,"timestamp":42}"""
        for (payload in listOf(bare, wrapped)) {
            val result = DealerFrame.decode(message(cluster, payloads = "[$payload,{}]")) as DealerFrame.Cluster
            assertEquals(Json.parseToJsonElement(payload), result.payload)
            assertFalse(result.toString().contains("fixture-id"))
        }
    }

    @Test fun acceptsPlainBase64AndGzipByHeaderOrMagic() {
        val payload = """{"cluster":{"name":"腕表🎵"}}"""
        val expected = Json.parseToJsonElement(payload)
        val bytes = payload.encodeToByteArray()
        val compressed = gzip(bytes)
        assertEquals(expected, encoded(bytes)?.payload)
        assertEquals(expected, encoded(compressed)?.payload)
        assertEquals(expected, encoded(compressed, """{"tRANSFER-encoding":"GZip"}""")?.payload)
    }

    @Test fun ignoresCommandsOtherTopicsAndInvalidFirstPayloads() {
        assertNull(DealerFrame.decode(message(cluster, payloads = "[{}]", type = "request")))
        assertNull(DealerFrame.decode(message("$cluster/other", payloads = "[{}]")))
        assertNull(DealerFrame.decode(message("${cluster}ed", payloads = "[{}]")))
        for (payloads in listOf("{}", "null", "[]", "[null,{}]", "[0]", "[[]]", "[\"!not-base64\",{}]")) {
            assertNull(DealerFrame.decode(message(cluster, payloads = payloads)))
        }
    }

    @Test fun malformedDataCannotFallBackToAnotherEncoding() {
        val valid = "{}".encodeToByteArray()
        assertNull(encoded(valid, """{"Transfer-Encoding":"gzip"}"""))
        assertNull(encoded(valid, """{"Transfer-Encoding":"br"}"""))
        assertNull(encoded(gzip(valid).dropLast(1).toByteArray()))
        val invalidUtf8 = "{\"name\":\"".encodeToByteArray() + 0xff.toByte() + "\"}".encodeToByteArray()
        assertNull(encoded(invalidUtf8))
        assertNull(encoded(gzip(invalidUtf8)))
        for (json in listOf("[]", "null", "{", "{}{}", """{"id":invalid}""", """{"id":01}""")) {
            assertNull(encoded(json.encodeToByteArray()))
        }
    }

    @Test fun limitsWireSizeInUtf8BytesNotCharacters() {
        val start = """{"type":"ping","name":"表"}"""
        val exact = start + " ".repeat(limit - start.encodeToByteArray().size)
        assertSame(DealerFrame.Ping, DealerFrame.decode(exact))
        assertNull(DealerFrame.decode("$exact "))
        assertNull(DealerFrame.decode(start.padEnd(limit + 1)))
    }

    @Test fun checksInflatedSizeThroughEndOfStream() {
        val exact = "{}".padEnd(limit).encodeToByteArray()
        assertEquals(Json.parseToJsonElement("{}"), encoded(gzip(exact))?.payload)
        assertNull(encoded(gzip(exact + ' '.code.toByte())))
    }

    @Test fun limitsNestedContainersButNotBracketsInsideStrings() {
        val deep = "{\"n\":" + "[".repeat(1000) + "]".repeat(1000) + "}"
        assertNull(DealerFrame.decode(message(cluster, payloads = "[$deep]")))
        assertNull(encoded(gzip(deep.encodeToByteArray())))
        val quoted = """{"text":${JsonPrimitive("\"\\[".repeat(100))}}"""
        assertEquals(Json.parseToJsonElement(quoted), encoded(quoted.encodeToByteArray())?.payload)
    }

    @Test fun binaryClusterModePreservesRawAndGzippedProtobufClusterUpdates() {
        // ClusterUpdate { field 1 (cluster): Cluster { field 2 (active_device_id): "wear" } }
        val inner = byteArrayOf(0x12, 0x04) + "wear".encodeToByteArray()
        val update = byteArrayOf(0x0A, inner.size.toByte()) + inner

        // Observer mode (default binaryCluster=false) still rejects non-JSON binary payloads.
        assertNull(encoded(update))
        assertNull(encoded(gzip(update)))

        // Receiver mode (binaryCluster=true) decodes raw and gzipped protobuf pushes.
        for (raw in listOf(update, gzip(update))) {
            val b64 = Base64.getEncoder().encodeToString(raw)
            val headers = if (raw === update) "{}" else """{"Transfer-Encoding":"gzip"}"""
            val frame = DealerFrame.decode(message(cluster, headers, "[\"$b64\"]"), binaryCluster = true) as DealerFrame.BinaryCluster
            assertEquals("wear", activeDeviceOfUpdate(frame.bytes))
        }
    }

    private fun message(uri: String, headers: String = "{}", payloads: String = "[]", type: String = "message") =
        """{"type":"$type","uri":"$uri","headers":$headers,"payloads":$payloads}"""

    private fun encoded(bytes: ByteArray, headers: String = "{}"): DealerFrame.Cluster? {
        val base64 = Base64.getEncoder().encodeToString(bytes)
        return DealerFrame.decode(message(cluster, headers, "[\"$base64\"]")) as DealerFrame.Cluster?
    }

    private fun gzip(bytes: ByteArray): ByteArray = ByteArrayOutputStream().let { output ->
        GZIPOutputStream(output).use { it.write(bytes) }
        output.toByteArray()
    }
}

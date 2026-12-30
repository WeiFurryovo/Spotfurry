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

class ReceiverRequestTest {
    private val topic = "hm://connect-state/v1/player/command"
    private val pause = """{"endpoint":"pause"}"""
    private val gzipHeader = """{"tRansfer-Encoding":"GZip"}"""
    private val identity = """{"Transfer-Encoding":"identity"}"""

    @Test fun acceptsOnlyTheExactRequestTopicAndAnOpaqueStringKey() {
        for (ident in listOf(topic, "$topic/")) {
            val request = read(frame(ident = ident))
            assertEquals("fixture-key", request.key)
            assertEquals("phone_1.~", request.sender)
            assertEquals(42L, request.messageId)
            assertNull(request.target)
        }
        for (ident in listOf("", "$topic//", "$topic/other", "${topic}s", "$topic?q", "hm://connect-state/v1/cluster")) {
            assertNull(DealerFrame.decode(frame(ident = ident)))
        }
        assertNull(DealerFrame.decode(frame().replace("message_ident", "uri")))
        assertNull(DealerFrame.decode(frame().replace("\"request\"", "\"message\"")))
        for (key in listOf("\"\"", "\" \"", "null", "42", "true", "[]", "{}")) {
            assertNull(DealerFrame.decode(frame(key = key)))
        }
    }

    @Test fun acceptsOnlyUnsigned32BitJsonIntegerIds() {
        for (id in listOf("0", "2147483648", "4294967295")) {
            assertEquals(id.toLong(), read(frame(body(id = id))).messageId)
        }
        for (id in listOf("-1", "4294967296", "18446744073709551616", "1.0", "1e2", "\"9\"", "null", "true", "[]", "{}")) {
            assertNull(DealerFrame.decode(frame(body(id = id))))
        }
        assertNull(DealerFrame.decode(frame(body().replace("message_id", "other"))))
    }

    @Test fun rejectsMalformedDeviceIdsAtEitherEnd() {
        val invalid = listOf("", ".", "..", " ", "a/b", "a?b", "a\n", "设备", "a".repeat(257)).map { JsonPrimitive(it).toString() }
        for (bad in invalid + listOf("null", "true", "7", "[]", "{}")) {
            assertNull(DealerFrame.decode(frame(body(sender = bad))))
            assertNull(DealerFrame.decode(frame(body(extra = """, "target_device_id":$bad"""))))
            assertNull(DealerFrame.decode(frame(body("""{"endpoint":"pause","target_device_id":$bad}"""))))
        }
        assertNull(DealerFrame.decode(frame(body().replace("sent_by_device_id", "other"))))
    }

    @Test fun validatesExplicitTargetsAcrossLayersButNeverUsesAnAliasAsAnId() {
        val alias = """{"endpoint":"pause","target_alias_id":5}"""
        val untargeted = read(frame(body(alias)))
        assertNull(untargeted.target)
        assertSame(ReceiverAction.Pause, untargeted.action)
        val command = """{"endpoint":"pause","target_device_id":"watch"}"""
        val watch = """, "target_device_id":"watch" """
        val other = """, "target_device_id":"other" """
        assertEquals("watch", read(frame(body(command))).target)
        assertEquals("watch", read(frame(body(alias, extra = watch))).target)
        assertEquals("watch", read(frame(body(command, extra = watch), extra = watch)).target)
        assertNull(DealerFrame.decode(frame(body(command, extra = other))))
        assertNull(DealerFrame.decode(frame(body(command), extra = other)))
        val packed = packed(gzip(body(command))).dropLast(1) + other + "}"
        assertNull(DealerFrame.decode(frame(packed, gzipHeader)))
    }

    @Test fun supportsOnlyRelativeTransportControlsAndIgnoresInertMetadata() {
        for ((endpoint, action) in mapOf(
            "pause" to ReceiverAction.Pause, "resume" to ReceiverAction.Resume,
            "skip_next" to ReceiverAction.Next, "skip_prev" to ReceiverAction.Previous
        )) {
            val command = """{"endpoint":"$endpoint","logging_params":{"ids":[{"s":"x:y"}]},"play_origin":{}}"""
            assertSame(action, read(frame(body(command))).action)
        }
    }

    @Test fun decodesIndividualTogglesWithoutChangingOtherOptions() {
        for (enabled in listOf(true, false)) {
            for ((name, expected) in mapOf(
                "shuffling_context" to ReceiverAction.Options(shuffle = enabled),
                "repeating_context" to ReceiverAction.Options(context = enabled),
                "repeating_track" to ReceiverAction.Options(track = enabled)
            )) {
                val single = """{"endpoint":"set_$name","value":$enabled}"""
                val partial = """{"endpoint":"set_options","$name":$enabled}"""
                assertEquals(expected, read(frame(body(single))).action)
                assertEquals(expected, read(frame(body(partial))).action)
            }
        }
    }

    @Test fun appliesMultipleOptionsOnlyAsAValidUnit() {
        val command = """{"endpoint":"set_options","shuffling_context":false,"repeating_context":true,"repeating_track":false}"""
        assertEquals(ReceiverAction.Options(false, true, false), read(frame(body(command))).action)
        for (bad in listOf("\"true\"", "\"false\"", "0", "1", "null", "[]", "{}")) {
            reject("""{"endpoint":"set_shuffling_context","value":$bad}""")
            reject("""{"endpoint":"set_options","shuffling_context":true,"repeating_track":$bad}""")
        }
        reject("""{"endpoint":"set_options"}""")
        reject("""{"endpoint":"set_options","value":true}""")
        reject("""{"endpoint":"set_options","repeating_context":true,"other":false}""")
        reject("""{"endpoint":"set_repeating_track"}""")
        reject("""{"endpoint":"set_repeating_track","repeating_track":true}""")
        reject("""{"endpoint":"pause","value":false}""")
    }

    @Test fun refusesTargetedSkipsInsteadOfAdvancingOneTrack() {
        for (endpoint in listOf("skip_next", "skip_prev")) {
            for (field in listOf("track", "track_uri", "track_uid", "uri", "skip_to", "options")) {
                reject("""{"endpoint":"$endpoint","$field":{"uri":"spotify:track:fixture"}}""")
            }
            reject("""{"endpoint":"$endpoint","track":null}""")
            reject("""{"endpoint":"$endpoint","uri":"https://example.invalid/"}""")
        }
    }

    @Test fun unsupportedAndMalformedCommandsKeepAnEnvelopeForNegativeReply() {
        for (endpoint in listOf("seek", "volume", "set_volume", "transfer", "play", "other", "PAUSE", " resume", topic)) {
            reject("""{"endpoint":"$endpoint"}""")
        }
        reject("\"pause\"")
        for (bad in listOf("null", "1", "true", "[]", "{}")) {
            reject(bad)
            reject("""{"endpoint":$bad}""")
        }
        reject("""{"endpoint":"resume","uri":"spotify:track:fixture"}""")
    }

    @Test fun acceptsBoundedBase64IdentityAndGzip() {
        val raw = body().encodeToByteArray()
        val compressed = gzip(body())
        assertSame(ReceiverAction.Pause, read(frame(packed(raw), identity)).action)
        assertSame(ReceiverAction.Pause, read(frame(packed(compressed), gzipHeader)).action)
        assertSame(ReceiverAction.Pause, read(frame(packed(compressed))).action)
        assertSame(ReceiverAction.Pause, read(frame(packed(raw))).action)
    }

    @Test fun rejectsBrokenOrAmbiguousEncodingsWithoutFallback() {
        val raw = packed(body().encodeToByteArray())
        val zipped = gzip(body())
        for (headers in listOf("[]", "null", gzipHeader, """{"Transfer-Encoding":"br"}""",
            """{"Transfer-Encoding":1}""", """{"Transfer-Encoding":"identity","transfer-encoding":"identity"}""")) {
            assertNull(DealerFrame.decode(frame(raw, headers)))
        }
        assertNull(DealerFrame.decode(frame(packed(zipped), identity)))
        assertNull(DealerFrame.decode(frame(packed(zipped.copyOf(zipped.size - 1)), gzipHeader)))
        assertNull(DealerFrame.decode(frame(packed(byteArrayOf(0xff.toByte())), identity)))
        assertNull(DealerFrame.decode(frame(body(), gzipHeader)))
        assertNull(DealerFrame.decode(frame("""{"compressed":"!bad"}""")))
        assertNull(DealerFrame.decode(frame(body(extra = """, "compressed":null"""))))
        assertNull(DealerFrame.decode(frame(raw.dropLast(1) + """, "command":$pause}""")))
    }

    @Test fun limitsExpansionAndNestingEvenWhenCompressed() {
        val exact = body().padEnd(1 shl 20)
        assertSame(ReceiverAction.Pause, read(frame(packed(gzip(exact)), gzipHeader)).action)
        assertNull(DealerFrame.decode(frame(packed(gzip("$exact ")), gzipHeader)))
        val deep = body(extra = ",\"data\":" + "[".repeat(65) + "]".repeat(65))
        assertNull(DealerFrame.decode(frame(packed(gzip(deep)), gzipHeader)))
    }

    @Test fun refusesDuplicateKeysEvenInAnInflatedCommand() {
        assertNull(DealerFrame.decode(frame(extra = """, "key":"second" """)))
        val duplicate = body("""{"endpoint":"play","\u0065ndpoint":"resume"}""")
        assertNull(DealerFrame.decode(frame(duplicate)))
        assertNull(DealerFrame.decode(frame(packed(gzip(duplicate)), gzipHeader)))
    }

    @Test fun replyEscapesTheKeyAndNeverEchoesTheCommandOrSender() {
        val key = "fixture-key:\"\\\n表"
        val encoded = JsonPrimitive(key).toString()
        val decoded = DealerFrame.decode(frame(key = encoded)) as DealerFrame.Request
        val request = decoded.request
        assertEquals(key, request.key)
        for (success in listOf(true, false)) {
            val expected = """{"type":"reply","key":$encoded,"payload":{"success":$success}}"""
            assertEquals(Json.parseToJsonElement(expected), Json.parseToJsonElement(request.reply(success)))
        }
        for (text in listOf(request.toString(), decoded.toString())) {
            assertFalse(text.contains("fixture-key"))
            assertFalse(text.contains(request.sender))
            assertFalse(text.contains("pause"))
        }
    }

    private fun reject(command: String) {
        val request = read(frame(body(command)))
        assertNull(request.action)
        assertEquals("fixture-key", request.key)
    }

    private fun read(wire: String) = (DealerFrame.decode(wire) as DealerFrame.Request).request

    private fun frame(
        payload: String = body(), headers: String = "{}", ident: String = topic,
        key: String = "\"fixture-key\"", extra: String = ""
    ) = """{"type":"request","message_ident":"$ident","key":$key,"headers":$headers,"payload":$payload$extra}"""

    private fun body(
        command: String = pause, id: String = "42", sender: String = "\"phone_1.~\"", extra: String = ""
    ) = """{"message_id":$id,"sent_by_device_id":$sender,"command":$command$extra}"""

    private fun packed(bytes: ByteArray) = """{"compressed":"${Base64.getEncoder().encodeToString(bytes)}"}"""

    private fun gzip(text: String): ByteArray = ByteArrayOutputStream().let { output ->
        GZIPOutputStream(output).use { it.write(text.encodeToByteArray()) }
        output.toByteArray()
    }
}

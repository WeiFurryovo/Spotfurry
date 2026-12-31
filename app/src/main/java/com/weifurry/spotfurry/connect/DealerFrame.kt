package com.weifurry.spotfurry.connect

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.Base64
import java.util.regex.Pattern
import java.util.zip.GZIPInputStream
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** Incoming frames from an already authorized Connect connection. */
internal sealed interface DealerFrame {
    data object Pong : DealerFrame
    data object Ping : DealerFrame

    // Keep connection IDs, request keys and account state out of generated toString() output.
    class Hello(val connectionId: String) : DealerFrame
    class Cluster(val payload: JsonObject) : DealerFrame
    class BinaryCluster(val bytes: ByteArray) : DealerFrame
    class Request(val request: ReceiverRequest) : DealerFrame

    companion object {
        private const val MAX_BYTES = 1 shl 20
        private const val MAX_DEPTH = 64
        private const val CONNECTIONS = "hm://pusher/v1/connections/"
        private const val CLUSTER = "hm://connect-state/v1/cluster"
        private const val COMMAND = "hm://connect-state/v1/player/command"

        fun decode(text: String, binaryCluster: Boolean = false): DealerFrame? {
            if (text.length > MAX_BYTES) return null
            return try {
                if (text.encodeToByteArray(throwOnInvalidSequence = true).size > MAX_BYTES) return null
                val frame = parseObject(text) ?: return null
                when (frame["type"].string()) {
                    "pong" -> Pong
                    "ping" -> Ping
                    "message" -> message(frame, binaryCluster)
                    "request" -> request(frame)
                    else -> null
                }
            } catch (_: IllegalArgumentException) {
                // JSON and base64 exceptions may contain the original input.
                null
            } catch (_: IOException) {
                // Invalid UTF-8 or corrupt gzip data.
                null
            }
        }

        private fun message(frame: JsonObject, binaryCluster: Boolean): DealerFrame? {
            val uri = frame["uri"].string() ?: return null
            val headers = frame["headers"] ?: JsonObject(emptyMap())
            if (headers !is JsonObject) return null
            if (uri.startsWith(CONNECTIONS)) {
                if (uri.any { it !in '!'..'~' }) return null
                val id = headers.header("spotify-connection-id") ?: return null
                // This value will be reused as an HTTP header. Never trim or repair it.
                if (id.length !in 1..4096 || id.any { it !in '!'..'~' }) return null
                return Hello(id)
            }
            if (uri != CLUSTER && !(binaryCluster && uri.startsWith("$CLUSTER/"))) return null
            val first = (frame["payloads"] as? JsonArray)?.firstOrNull() ?: return null
            if (first is JsonObject) return Cluster(first)
            val encoded = first.string() ?: return null
            val encoding = headers.header("transfer-encoding")?.lowercase()
            val bytes = decodeBytes(encoded, encoding) ?: return null
            val json = try {
                parseObject(bytes.decodeToString(throwOnInvalidSequence = true))
            } catch (_: Exception) {
                null
            }
            if (json != null) return Cluster(json)
            return if (binaryCluster && bytes.isNotEmpty()) BinaryCluster(bytes) else null
        }

        private fun request(frame: JsonObject): Request? {
            val ident = frame["message_ident"].string()
            if (ident != COMMAND && ident != "$COMMAND/") return null
            val key = frame["key"].string()?.takeIf { it.length <= 1024 && it.isNotBlank() } ?: return null
            val headers = frame["headers"] ?: JsonObject(emptyMap())
            if (headers !is JsonObject) return null
            val encoding = headers.header("transfer-encoding")?.lowercase()
            val payload = frame["payload"] as? JsonObject ?: return null
            val body = if ("compressed" in payload) {
                // Never fall back to a second, uncompressed command in the same envelope.
                if ("command" in payload || "message_id" in payload || "sent_by_device_id" in payload) return null
                val encoded = payload["compressed"].string() ?: return null
                unpack(encoded, encoding, command = true) ?: return null
            } else {
                if (encoding != null && encoding != "identity") return null
                payload
            }
            return ReceiverRequest.parse(key, frame, body)?.let(::Request)
        }

        private fun decodeBytes(encoded: String, encoding: String?, command: Boolean = false): ByteArray? {
            val bytes = Base64.getDecoder().decode(encoded)
            val magic = bytes.size >= 2 && bytes[0] == 0x1f.toByte() && bytes[1] == 0x8b.toByte()
            val gzip = when (encoding) {
                "gzip" -> true
                null -> magic
                "identity" -> !command && magic // Preserve cluster sniffing, respect explicit command encoding.
                else -> return null
            }
            return if (gzip) inflate(bytes) else bytes
        }

        private fun unpack(encoded: String, encoding: String?, command: Boolean = false): JsonObject? {
            val json = decodeBytes(encoded, encoding, command) ?: return null
            return parseObject(json.decodeToString(throwOnInvalidSequence = true), command)
        }

        private fun JsonElement?.string(): String? = (this as? JsonPrimitive)?.takeIf { it.isString }?.content

        private fun JsonObject.header(name: String): String? {
            var value: String? = null
            for ((key, field) in this) {
                if (key.lowercase() != name) continue
                require(value == null) // Ambiguous case variants.
                value = requireNotNull(field.string())
            }
            return value
        }

        private fun inflate(bytes: ByteArray): ByteArray? = GZIPInputStream(bytes.inputStream()).use { input ->
            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
            val output = ByteArrayOutputStream(buffer.size)
            while (true) {
                // Read one extra byte at the limit to distinguish EOF from overflow.
                val remaining = MAX_BYTES - output.size()
                val count = input.read(buffer, 0, minOf(buffer.size, remaining + 1))
                if (count < 0) break
                if (count > remaining) return@use null
                output.write(buffer, 0, count)
            }
            output.toByteArray()
        }

        // JsonElement can retain arbitrary bare tokens. Check literals and bound nesting
        // before building either the outer tree or an inflated tree on the watch.
        private val literal = Pattern.compile(
            """(?:true|false|null|-?(?:0|[1-9][0-9]*)(?:\.[0-9]+)?(?:[eE][+-]?[0-9]+)?)(?=[,\]} \t\r\n]|\z)"""
        )

        // Registration returns unwrapped UTF-8 JSON, subject to the same nesting limit as a push.
        internal fun parseObject(text: String, commandPayload: Boolean = false): JsonObject? {
            if (text.length > MAX_BYTES) return null
            var members = 0
            var depth = 0
            var i = 0
            val token = literal.matcher(text)
            while (i < text.length) {
                when (text[i++]) {
                    '"' -> while (i < text.length) {
                        when (text[i++]) {
                            '"' -> break
                            '\\' -> i++
                            in '\u0000'..'\u001f' -> return null
                        }
                    }
                    '{', '[' -> if (++depth > MAX_DEPTH) return null
                    '}', ']' -> if (--depth < 0) return null
                    ':' -> members++
                    ' ', '\n', '\r', '\t', ',' -> Unit
                    else -> {
                        if (!token.region(i - 1, text.length).lookingAt()) return null
                        i = token.end()
                    }
                }
            }
            val root = Json.parseToJsonElement(text) as? JsonObject ?: return null
            // JsonObject keeps only the last duplicate key. Each colon outside a string
            // must survive as one member before we can act on a request or its payload.
            if ((commandPayload || root["type"].string() == "request") && root.memberCount() != members) return null
            return root
        }

        private fun JsonElement.memberCount(): Int = when (this) {
            is JsonObject -> size + values.sumOf { it.memberCount() }
            is JsonArray -> sumOf { it.memberCount() }
            else -> 0
        }
    }
}

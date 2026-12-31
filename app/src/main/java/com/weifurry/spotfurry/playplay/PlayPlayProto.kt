package com.weifurry.spotfurry.playplay

import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets

internal sealed interface PbVal {
    data class Varint(val value: Long) : PbVal
    data class Bytes(val value: ByteArray) : PbVal
}

internal data class CollectionItem(
    val identifier: String,
    val addedAtSeconds: Long = 0L,
    val isRemoved: Boolean = false
)

internal data class CollectionPageResponse(
    val items: List<CollectionItem>,
    val nextPageToken: String?
)

/**
 * Dependency-free wire-format Protobuf helpers matching `rust/playplay_core/src/proto.rs`.
 */
internal object PlayPlayProto {
    fun encodeVarint(value: Long, out: ByteArrayOutputStream) {
        var v = value
        while (true) {
            val b = (v and 0x7FL).toInt()
            v = v ushr 7
            if (v != 0L) {
                out.write(b or 0x80)
            } else {
                out.write(b)
                return
            }
        }
    }

    fun encodeVarintField(fieldNum: Int, value: Long, out: ByteArrayOutputStream) {
        if (value == 0L) return
        encodeVarint((fieldNum.toLong() shl 3) or 0L, out)
        encodeVarint(value, out)
    }

    fun encodeBytesField(fieldNum: Int, data: ByteArray, out: ByteArrayOutputStream) {
        if (data.isEmpty()) return
        encodeVarint((fieldNum.toLong() shl 3) or 2L, out)
        encodeVarint(data.size.toLong(), out)
        out.write(data)
    }

    fun encodeStringField(fieldNum: Int, value: String, out: ByteArrayOutputStream) {
        encodeBytesField(fieldNum, value.toByteArray(StandardCharsets.UTF_8), out)
    }

    fun parseFields(buf: ByteArray): List<Pair<Int, PbVal>> {
        var pos = 0
        val out = ArrayList<Pair<Int, PbVal>>()

        fun readVarint(): Long {
            var res = 0L
            var shift = 0
            while (pos < buf.size) {
                val b = buf[pos++].toInt() and 0xFF
                res = res or ((b and 0x7F).toLong() shl shift)
                if ((b and 0x80) == 0) return res
                shift += 7
                if (shift >= 64) throw IllegalArgumentException("varint overflow")
            }
            throw IllegalArgumentException("truncated varint")
        }

        while (pos < buf.size) {
            val tag = readVarint()
            val fieldNum = (tag ushr 3).toInt()
            val wireType = (tag and 7L).toInt()
            when (wireType) {
                0 -> out += fieldNum to PbVal.Varint(readVarint())
                2 -> {
                    val lenLong = readVarint()
                    if (lenLong < 0 || lenLong > Int.MAX_VALUE) {
                        throw IllegalArgumentException("invalid bytes length")
                    }
                    val len = lenLong.toInt()
                    if (pos + len > buf.size) throw IllegalArgumentException("truncated bytes field")
                    out += fieldNum to PbVal.Bytes(buf.copyOfRange(pos, pos + len))
                    pos += len
                }
                1 -> {
                    if (pos + 8 > buf.size) break
                    pos += 8
                }
                5 -> {
                    if (pos + 4 > buf.size) break
                    pos += 4
                }
                else -> break
            }
        }
        return out
    }

    fun encodePlayPlayRequest(version: Long, token: ByteArray, timestampSeconds: Long): ByteArray {
        require(token.size == 16) { "token must be 16 bytes" }
        val out = ByteArrayOutputStream(48)
        encodeVarintField(1, version, out)
        encodeBytesField(2, token, out)
        encodeVarintField(4, 1L, out) // INTERACTIVE
        encodeVarintField(5, 1L, out) // AUDIO_TRACK
        encodeVarintField(6, timestampSeconds, out)
        return out.toByteArray()
    }

    fun parsePlayPlayResponse(data: ByteArray): ByteArray {
        for ((fieldNum, value) in parseFields(data)) {
            if (fieldNum == 1 && value is PbVal.Bytes && value.value.size == 16) {
                return value.value
            }
        }
        throw IllegalStateException("PlayPlay response missing 16-byte obfuscated_key")
    }

    fun encodeClientTokenRequest(clientVersion: String, clientId: String, deviceId: String): ByteArray {
        val winData = ByteArrayOutputStream().apply {
            encodeVarintField(1, 10L, this)
            encodeVarintField(3, 22631L, this)
            encodeVarintField(5, 9L, this)
        }.toByteArray()

        val platData = ByteArrayOutputStream().apply {
            encodeBytesField(4, winData, this)
        }.toByteArray()

        val sdkData = ByteArrayOutputStream().apply {
            encodeBytesField(1, platData, this)
            encodeStringField(2, deviceId, this)
        }.toByteArray()

        val clientData = ByteArrayOutputStream().apply {
            encodeStringField(1, clientVersion, this)
            encodeStringField(2, clientId, this)
            encodeBytesField(3, sdkData, this)
        }.toByteArray()

        return ByteArrayOutputStream().apply {
            encodeVarintField(1, 1L, this)
            encodeBytesField(2, clientData, this)
        }.toByteArray()
    }

    fun encodeExtendedMetadataRequest(trackId: String): ByteArray {
        val uri = "spotify:track:$trackId"
        val q1 = ByteArrayOutputStream().apply { encodeVarintField(1, 10L, this) }.toByteArray() // TRACK_V4
        val q2 = ByteArrayOutputStream().apply { encodeVarintField(1, 52L, this) }.toByteArray() // AUDIO_FILES

        val entity = ByteArrayOutputStream().apply {
            encodeStringField(1, uri, this)
            encodeBytesField(2, q1, this)
            encodeBytesField(2, q2, this)
        }.toByteArray()

        return ByteArrayOutputStream().apply {
            encodeBytesField(2, entity, this)
        }.toByteArray()
    }

    fun extractOggFileIdFromMetadata(
        metaPb: ByteArray,
        formatOrder: LongArray = PlayPlayQuality.NORMAL_160.formatOrder
    ): String {
        val files = LinkedHashMap<Long, String>()

        fun scan(buf: ByteArray, depth: Int) {
            if (depth > 6) return
            val fields = try {
                parseFields(buf)
            } catch (_: Exception) {
                return
            }
            var f1: ByteArray? = null
            var f2: Long? = null
            for ((num, value) in fields) {
                when {
                    num == 1 && value is PbVal.Bytes && value.value.size == 20 -> f1 = value.value
                    num == 2 && value is PbVal.Varint -> f2 = value.value
                }
            }
            if (f1 != null && f2 != null && fields.size <= 3 && !isCoverHashPrefix(f1)) {
                files[f2] = toLowerHex(f1)
                return
            }
            for ((_, value) in fields) {
                if (value is PbVal.Bytes && value.value.size >= 22) {
                    scan(value.value, depth + 1)
                }
            }
        }

        scan(metaPb, 0)
        for (preferred in formatOrder) {
            files[preferred]?.let { return it }
        }
        throw IllegalStateException("No Ogg Vorbis AudioFile found in extended-metadata")
    }

    private fun isCoverHashPrefix(bytes: ByteArray): Boolean =
        bytes.size >= 4 &&
            bytes[0] == 0xAB.toByte() &&
            bytes[1] == 0x67.toByte() &&
            bytes[2] == 0x61.toByte() &&
            bytes[3] == 0x6D.toByte()

    fun encodeCollectionPageRequest(
        username: String,
        set: String,
        paginationToken: String? = null,
        limit: Int = 300
    ): ByteArray = ByteArrayOutputStream().apply {
        encodeStringField(1, username, this)
        encodeStringField(2, set, this)
        if (!paginationToken.isNullOrEmpty()) encodeStringField(3, paginationToken, this)
        if (limit > 0) encodeVarintField(4, limit.toLong(), this)
    }.toByteArray()

    fun parseCollectionPageResponse(data: ByteArray): CollectionPageResponse {
        val items = ArrayList<CollectionItem>()
        var nextPageToken: String? = null
        for ((fieldNum, value) in parseFields(data)) {
            when {
                fieldNum == 1 && value is PbVal.Bytes -> parseCollectionItem(value.value)?.let(items::add)
                fieldNum == 2 && value is PbVal.Bytes -> {
                    nextPageToken = value.value.toString(StandardCharsets.UTF_8).takeIf { it.isNotEmpty() }
                }
            }
        }
        return CollectionPageResponse(items = items, nextPageToken = nextPageToken)
    }

    fun encodeCollectionWriteRequest(
        username: String,
        set: String,
        items: List<CollectionItem>,
        clientUpdateId: String
    ): ByteArray = ByteArrayOutputStream().apply {
        encodeStringField(1, username, this)
        encodeStringField(2, set, this)
        for (item in items) {
            encodeBytesField(3, encodeCollectionItem(item), this)
        }
        encodeStringField(4, clientUpdateId, this)
    }.toByteArray()

    private fun encodeCollectionItem(item: CollectionItem): ByteArray = ByteArrayOutputStream().apply {
        encodeStringField(1, item.identifier, this)
        if (item.addedAtSeconds > 0L) encodeVarintField(2, item.addedAtSeconds, this)
        if (item.isRemoved) encodeVarintField(3, 1L, this)
    }.toByteArray()

    private fun parseCollectionItem(data: ByteArray): CollectionItem? {
        var identifier: String? = null
        var addedAt = 0L
        var removed = false
        for ((fieldNum, value) in parseFields(data)) {
            when {
                fieldNum == 1 && value is PbVal.Bytes -> identifier = value.value.toString(StandardCharsets.UTF_8)
                fieldNum == 2 && value is PbVal.Varint -> addedAt = value.value
                fieldNum == 3 && value is PbVal.Varint -> removed = value.value != 0L
            }
        }
        val id = identifier?.takeIf { it.isNotEmpty() } ?: return null
        return CollectionItem(identifier = id, addedAtSeconds = addedAt, isRemoved = removed)
    }

    internal fun toLowerHex(bytes: ByteArray): String {
        val chars = CharArray(bytes.size * 2)
        val hex = "0123456789abcdef"
        for (i in bytes.indices) {
            val v = bytes[i].toInt() and 0xFF
            chars[i * 2] = hex[v ushr 4]
            chars[i * 2 + 1] = hex[v and 0x0F]
        }
        return String(chars)
    }
}

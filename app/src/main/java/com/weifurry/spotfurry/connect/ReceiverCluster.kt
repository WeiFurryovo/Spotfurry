@file:OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)

package com.weifurry.spotfurry.connect

import com.weifurry.spotfurry.data.spotify.SpotifySessionException
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import kotlinx.serialization.protobuf.ProtoBuf
import kotlinx.serialization.protobuf.ProtoNumber

/**
 * Minimal Protobuf readers matching Flutify `device_player_state.dart`:
 * - `activeDeviceOfCluster(bytes)` reads field 2 (`active_device_id`) from `connectstate.Cluster`.
 * - `clusterOfUpdate(bytes)` reads field 1 (`cluster`) from `connectstate.ClusterUpdate`.
 * - `activeDeviceOfUpdate(bytes)` extracts `active_device_id` from a pushed `ClusterUpdate`
 *   (falling back to bare `Cluster` if field 1 is not present).
 * Unknown fields are skipped automatically without failing on server schema additions.
 */
internal fun activeDeviceOfCluster(bytes: ByteArray): String? {
    var active: String? = null
    forEachProtoField(bytes) { number, wireType, slice ->
        if (number == 2 && wireType == 2 && slice != null && slice.isNotEmpty()) {
            val text = slice.decodeToString()
            if (text.isNotEmpty()) active = text
        }
    }
    return active
}

internal fun clusterOfUpdate(bytes: ByteArray): ByteArray? {
    var cluster: ByteArray? = null
    forEachProtoField(bytes) { number, wireType, slice ->
        if (number == 1 && wireType == 2 && slice != null && slice.isNotEmpty()) {
            cluster = slice
        }
    }
    return cluster
}

internal fun activeDeviceOfUpdate(bytes: ByteArray): String? {
    val inner = clusterOfUpdate(bytes)
    if (inner != null) return activeDeviceOfCluster(inner)
    return activeDeviceOfCluster(bytes)
}

private fun forEachProtoField(
    data: ByteArray,
    onField: (number: Int, wireType: Int, bytes: ByteArray?) -> Unit
) {
    var pos = 0
    fun readVarint(): Long? {
        var result = 0L
        var shift = 0
        while (pos < data.size && shift < 64) {
            val b = data[pos++].toInt() and 0xFF
            result = result or ((b and 0x7F).toLong() shl shift)
            if ((b and 0x80) == 0) return result
            shift += 7
        }
        return null
    }
    while (pos < data.size) {
        val tag = readVarint() ?: return
        val field = (tag ushr 3).toInt()
        val wireType = (tag and 7L).toInt()
        if (field <= 0) return
        when (wireType) {
            0 -> if (readVarint() == null) return else onField(field, 0, null)
            1 -> {
                if (data.size - pos < 8) return
                pos += 8
                onField(field, 1, null)
            }
            2 -> {
                val lenLong = readVarint() ?: return
                if (lenLong < 0 || lenLong > data.size - pos) return
                val len = lenLong.toInt()
                val slice = data.copyOfRange(pos, pos + len)
                pos += len
                onField(field, 2, slice)
            }
            5 -> {
                if (data.size - pos < 4) return
                pos += 4
                onField(field, 5, null)
            }
            else -> return
        }
    }
}

/** Bare connectstate.Cluster response projection. Retained for strict binary echo verification. */
internal fun receiverCluster(bytes: ByteArray): ConnectCluster = try {
    require(bytes.size in 1..262144)
    val cluster = ProtoBuf.decodeFromByteArray(EchoCluster.serializer(), bytes)
    require(cluster.devices.size in 1..128 && cluster.stamp >= 0)
    val seen = HashSet<String>()
    ConnectCluster.parse(buildJsonObject {
        put("server_timestamp_ms", cluster.stamp)
        cluster.active.optional()?.let { put("active_device_id", it) }
        cluster.players.optional()?.let { put("player_state", Json.encodeToJsonElement(EchoPlayer.serializer(), it)) }
        putJsonObject("devices") {
            for (entry in cluster.devices) {
                val key = entry.keys.single()
                val info = entry.values.single()
                val caps = info.caps.optional()
                require(key.length in 1..256 && seen.add(key) && (info.ids.optional() ?: key) == key)
                putJsonObject(key) {
                    put("device_id", key)
                    put("is_offline", info.offline != 0)
                    put("is_observer", info.type == 102)
                    put("can_play", info.canPlay == 1 && info.blocks.isEmpty())
                    putJsonObject("capabilities") {
                        put("hidden", caps?.hidden != 0)
                        put("is_controllable", caps?.controllable == 1)
                        put("can_be_player", caps?.canPlay == 1)
                        put("connect_disabled", caps?.disabled != 0)
                        put("restrict_to_local", caps?.local != 0)
                    }
                }
            }
        }
    })
} catch (_: Exception) {
    throw SpotifySessionException("DATA")
}

private fun <T> List<T>.optional(): T? { require(size <= 1); return singleOrNull() }

@Serializable private class EchoCluster(
    @ProtoNumber(2) val active: List<String> = emptyList(),
    @ProtoNumber(3) val players: List<EchoPlayer> = emptyList(),
    @ProtoNumber(4) val devices: List<EchoEntry>,
    @ProtoNumber(9) val stamp: Long = 0
)

@Serializable private class EchoEntry(
    @ProtoNumber(1) val keys: List<String>,
    @ProtoNumber(2) val values: List<EchoInfo>
)

@Serializable private class EchoInfo(
    @ProtoNumber(1) val canPlay: Int = 0,
    @ProtoNumber(4) val caps: List<EchoCapabilities> = emptyList(),
    @ProtoNumber(7) val type: Int = 0,
    @ProtoNumber(10) val ids: List<String> = emptyList(),
    @ProtoNumber(21) val offline: Int = 0,
    @ProtoNumber(27) val blocks: List<String> = emptyList()
)

@Serializable private class EchoCapabilities(
    @ProtoNumber(2) val canPlay: Int = 0,
    @ProtoNumber(3) val local: Int = 0,
    @ProtoNumber(12) val hidden: Int = 0,
    @ProtoNumber(14) val disabled: Int = 0,
    @ProtoNumber(16) val controllable: Int = 0
)

@Serializable private class EchoPlayer(
    @ProtoNumber(4) val context_restrictions: EchoRestrictions? = null,
    @ProtoNumber(7) val track: EchoTrack? = null,
    @EncodeDefault @ProtoNumber(8) val playback_id: String = "",
    @ProtoNumber(12) val is_playing: Boolean = false,
    @ProtoNumber(13) val is_paused: Boolean = false,
    @ProtoNumber(14) val is_buffering: Boolean = false,
    @ProtoNumber(17) val restrictions: EchoRestrictions? = null
)

@Serializable private class EchoTrack(
    @ProtoNumber(1) val uri: String = "",
    @ProtoNumber(3) val metadata: Map<String, String> = emptyMap(),
    @ProtoNumber(6) val provider: String = "",
    @ProtoNumber(7) val restrictions: EchoRestrictions? = null
)

@Serializable private class EchoRestrictions(
    @ProtoNumber(14) val disallow_remote_control_reasons: List<String> = emptyList()
)

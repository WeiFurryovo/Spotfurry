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

/** Bare connectstate.Cluster response to an active PUT only. Project just the evidence used by
 * Registration.observe; never use a binary reply as a preflight or an observer's playback model.
 * No transfer data, other devices' metadata, history or queue is needed for an echo. */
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
    // Includes malformed wire types, truncated strings, duplicate map entries and invalid UTF-8.
    // Parsing exceptions can contain the payload. Never turn a parse error into a retry or ACK.
    throw SpotifySessionException("DATA")
}

// Decode identity-bearing fields as occurrences, so an ambiguous map or duplicate active ID
// cannot silently become a grant by last-value-wins. The proto3 device map is field 4 (singular).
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

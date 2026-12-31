@file:OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)

package com.weifurry.spotfurry.connect

import kotlinx.serialization.Serializable
import kotlinx.serialization.protobuf.ProtoBuf
import kotlinx.serialization.protobuf.ProtoNumber

/**
 * Outbound connectstate PutStateRequest (connect.proto, devices.proto, player.proto),
 * aligned with Flutify's `ConnectStateDevice` / librespot implementation.
 *
 * Both `NEW_DEVICE` registration and `PLAYER_STATE_CHANGED` active updates use binary
 * Protobuf (`application/x-protobuf`). Plain classes intentionally omit payload fields
 * from `toString()`.
 */
@Serializable
internal class ReceiverPut(
    @ProtoNumber(2) val device: Device,
    @ProtoNumber(3) val member_type: Member,
    @ProtoNumber(4) val is_active: Boolean = false,
    @ProtoNumber(5) val put_state_reason: Reason,
    @ProtoNumber(6) val message_id: Long,
    @ProtoNumber(7) val last_command_sent_by_device_id: String? = null,
    @ProtoNumber(8) val last_command_message_id: Long? = null,
    @ProtoNumber(9) val started_playing_at: Long? = null,
    @ProtoNumber(11) val has_been_playing_for_ms: Long? = null,
    @ProtoNumber(12) val client_side_timestamp: Long
) {
    @Serializable enum class Member { @ProtoNumber(2) CONNECT_STATE }
    @Serializable enum class Reason {
        @ProtoNumber(3) NEW_DEVICE,
        @ProtoNumber(4) PLAYER_STATE_CHANGED
    }
    @Serializable enum class Type { @ProtoNumber(13) SMARTWATCH }

    @Serializable class Empty

    @Serializable class ContextIndex(
        @ProtoNumber(2) val track: Int = 0
    )

    @Serializable class Device(
        @ProtoNumber(1) val device_info: Info,
        @ProtoNumber(2) val player_state: Player
    )

    @Serializable class Info(
        @ProtoNumber(1) val can_play: Boolean,
        @ProtoNumber(2) val volume: Int,
        @ProtoNumber(3) val name: String,
        @ProtoNumber(4) val capabilities: Capabilities,
        @ProtoNumber(6) val client_version: String,
        @ProtoNumber(7) val device_type: Type,
        @ProtoNumber(9) val spirc_version: String,
        @ProtoNumber(10) val device_id: String,
        @ProtoNumber(13) val client_id: String
    )

    @Serializable class Capabilities(
        @ProtoNumber(2) val can_be_player: Boolean,
        @ProtoNumber(5) val gaia_eq_connect_id: Boolean,
        @ProtoNumber(7) val is_observable: Boolean,
        @ProtoNumber(8) val volume_steps: Int = 0,
        @ProtoNumber(9) val supported_types: List<String>,
        @ProtoNumber(10) val command_acks: Boolean,
        @ProtoNumber(12) val hidden: Boolean = false,
        @ProtoNumber(13) val disable_volume: Boolean,
        @ProtoNumber(15) val supports_playlist_v2: Boolean,
        @ProtoNumber(16) val is_controllable: Boolean,
        @ProtoNumber(19) val supports_transfer_command: Boolean = false,
        @ProtoNumber(20) val supports_command_request: Boolean,
        @ProtoNumber(22) val needs_full_player_state: Boolean,
        @ProtoNumber(23) val supports_gzip_pushes: Boolean,
        @ProtoNumber(25) val supports_set_options_command: Boolean,
        @ProtoNumber(30) val supported_audio_quality: Int
    )

    @Serializable class Player(
        @ProtoNumber(1) val timestamp: Long,
        @ProtoNumber(2) val context_uri: String = "",
        @ProtoNumber(3) val context_url: String = "",
        @ProtoNumber(4) val context_restrictions: Empty,
        @ProtoNumber(5) val play_origin: Empty,
        @ProtoNumber(6) val index: ContextIndex? = null,
        @ProtoNumber(7) val track: Track? = null,
        @ProtoNumber(8) val playback_id: String = "",
        @ProtoNumber(9) val playback_speed: Double = 0.0,
        @ProtoNumber(10) val position_as_of_timestamp: Long = 0L,
        @ProtoNumber(11) val duration: Long = 0L,
        @ProtoNumber(12) val is_playing: Boolean = false,
        @ProtoNumber(13) val is_paused: Boolean = false,
        @ProtoNumber(14) val is_buffering: Boolean = false,
        @ProtoNumber(15) val is_system_initiated: Boolean = false,
        @ProtoNumber(16) val options: Options,
        @ProtoNumber(17) val restrictions: Restrictions,
        @ProtoNumber(18) val suppressions: Empty,
        @ProtoNumber(20) val next_tracks: List<Track> = emptyList(),
        @ProtoNumber(21) val context_metadata: Map<String, String> = emptyMap(),
        @ProtoNumber(23) val session_id: String,
        @ProtoNumber(24) val queue_revision: String = ""
    )

    @Serializable class Track(
        @ProtoNumber(1) val uri: String,
        @ProtoNumber(2) val uid: String,
        @ProtoNumber(3) val metadata: Map<String, String>,
        @ProtoNumber(6) val provider: String
    )

    @Serializable class Options(
        @ProtoNumber(1) val shuffling_context: Boolean = false,
        @ProtoNumber(2) val repeating_context: Boolean = false,
        @ProtoNumber(3) val repeating_track: Boolean = false
    )

    @Serializable class Restrictions(
        @ProtoNumber(1) val disallow_pausing_reasons: List<String> = emptyList(),
        @ProtoNumber(2) val disallow_resuming_reasons: List<String> = emptyList(),
        @ProtoNumber(3) val disallow_seeking_reasons: List<String> = emptyList(),
        @ProtoNumber(4) val disallow_peeking_prev_reasons: List<String> = emptyList(),
        @ProtoNumber(6) val disallow_skipping_prev_reasons: List<String> = emptyList(),
        @ProtoNumber(7) val disallow_skipping_next_reasons: List<String> = emptyList(),
        @ProtoNumber(8) val disallow_toggling_repeat_context_reasons: List<String> = emptyList(),
        @ProtoNumber(9) val disallow_toggling_repeat_track_reasons: List<String> = emptyList(),
        @ProtoNumber(10) val disallow_toggling_shuffle_reasons: List<String> = emptyList(),
        @ProtoNumber(12) val disallow_interrupting_playback_reasons: List<String> = emptyList(),
        @ProtoNumber(13) val disallow_transferring_playback_reasons: List<String> = emptyList(),
        @ProtoNumber(15) val disallow_inserting_into_next_tracks_reasons: List<String> = emptyList(),
        @ProtoNumber(16) val disallow_inserting_into_context_tracks_reasons: List<String> = emptyList(),
        @ProtoNumber(17) val disallow_reordering_in_next_tracks_reasons: List<String> = emptyList(),
        @ProtoNumber(18) val disallow_reordering_in_context_tracks_reasons: List<String> = emptyList(),
        @ProtoNumber(19) val disallow_removing_from_next_tracks_reasons: List<String> = emptyList(),
        @ProtoNumber(20) val disallow_removing_from_context_tracks_reasons: List<String> = emptyList(),
        @ProtoNumber(22) val disallow_playing_reasons: List<String> = emptyList(),
        @ProtoNumber(23) val disallow_stopping_reasons: List<String> = emptyList(),
        @ProtoNumber(25) val disallow_setting_playback_speed_reasons: List<String> = emptyList()
    )

    fun request(path: String): ConnectRequest {
        if (is_active) {
            require(device.player_state.track != null && put_state_reason == Reason.PLAYER_STATE_CHANGED)
        } else {
            require(device.player_state.track == null && put_state_reason == Reason.NEW_DEVICE)
        }
        return ConnectRequest("PUT", path, null, ProtoBuf.encodeToByteArray(serializer(), this))
    }
}

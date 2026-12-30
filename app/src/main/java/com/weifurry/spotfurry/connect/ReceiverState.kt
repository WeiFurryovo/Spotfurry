package com.weifurry.spotfurry.connect

import com.weifurry.spotfurry.data.spotify.SpotifyLibrarySong
import com.weifurry.spotfurry.data.spotify.isSpotifyCoverUrl
import com.weifurry.spotfurry.playback.WatchPhase
import com.weifurry.spotfurry.presentation.model.RepeatMode
import java.util.UUID

/** Only catalog metadata and the local player's actual state. No queue source or media locations. */
internal data class ReceiverState(
    val session: Long,
    val song: SpotifyLibrarySong,
    val phase: WatchPhase,
    val positionMs: Long,
    val durationMs: Long,
    val shuffle: Boolean = false,
    val repeat: RepeatMode = RepeatMode.Off,
    val canPrevious: Boolean = false,
    val canNext: Boolean = false,
    val busy: Boolean = false,
    val upcoming: List<SpotifyLibrarySong> = emptyList()
) {
    override fun toString() = "ReceiverState"
}

/** One instance per connection. Registration alone never claims playback. */
internal class ReceiverDevice(val id: String, name: String) {
    companion object {
        private val validId = Regex("[0-9a-f]{40}")
        private const val PREFIX = "/connect-state/v1/devices/"
        fun matches(path: String) = path.startsWith(PREFIX) && validId.matches(path.removePrefix(PREFIX))
        fun unregister(id: String): ConnectRequest {
            require(validId.matches(id))
            return ConnectRequest("DELETE", "$PREFIX$id", null)
        }
    }
    init { require(validId.matches(id)) { "Invalid receiver ID" } }

    val name = name.safeLabel(64).ifBlank { "Spotfurry" }
    private val path = "$PREFIX$id"
    private val sessionId = UUID.randomUUID().toString()
    private var localSession: Long? = null
    var playbackId = ""
        private set
    private var messageId = 0L
    private val info = ReceiverPut.Info(
        can_play = true, name = this.name, device_type = ReceiverPut.Type.SMARTWATCH, device_id = id,
        capabilities = ReceiverPut.Capabilities(
            can_be_player = true, hidden = false, is_observable = true, is_controllable = true,
            command_acks = true, needs_full_player_state = true, supports_command_request = true,
            supports_set_options_command = true, supports_transfer_command = false,
            disable_volume = true, supported_types = listOf("audio/track")
        )
    )

    fun register(now: Long): ConnectRequest = encode(now)

    fun publish(
        state: ReceiverState, now: Long, startedAt: Long, sender: String? = null, commandId: Long? = null
    ): ConnectRequest {
        require(state.song.playable) { "Unplayable receiver track" }
        return encode(now, state, startedAt, sender, commandId)
    }

    fun unregister(): ConnectRequest = unregister(id)
    override fun toString() = "ReceiverDevice"

    @Synchronized
    private fun encode(
        now: Long, state: ReceiverState? = null, startedAt: Long = 0L, sender: String? = null, commandId: Long? = null
    ): ConnectRequest {
        val time = now.coerceAtLeast(0L)
        messageId = messageId % MAX_MESSAGE_ID + 1L
        if (state != null && localSession != state.session) {
            localSession = state.session
            playbackId = UUID.randomUUID().toString().replace("-", "")
        }
        val receipt = state != null && sender != null && sender != id && sender != "." && sender != ".." &&
            senderId.matches(sender) && commandId != null && commandId in 0L..MAX_MESSAGE_ID
        return ReceiverPut(
            device = ReceiverPut.Device(info, state?.player(time, sessionId, playbackId)),
            member_type = ReceiverPut.Member.CONNECT_STATE,
            put_state_reason = if (state == null) ReceiverPut.Reason.NEW_DEVICE else ReceiverPut.Reason.PLAYER_STATE_CHANGED,
            is_active = state != null,
            client_side_timestamp = time,
            message_id = messageId,
            started_playing_at = if (state == null) null else startedAt.coerceIn(0L, time),
            last_command_sent_by_device_id = if (receipt) sender else null,
            last_command_message_id = if (receipt) commandId else null
        ).request(path)
    }
}

private const val MAX_MESSAGE_ID = 0xffff_ffffL
private const val QUEUE_LIMIT = 8
private val senderId = Regex("[A-Za-z0-9._~-]{1,256}")

private fun ReceiverState.player(now: Long, sessionId: String, playbackId: String): ReceiverPut.Player {
    val duration = durationMs.takeIf { it in 1L..Int.MAX_VALUE.toLong() }
        ?: (song.durationMs ?: 0).coerceAtLeast(0).toLong()
    val position = positionMs.coerceIn(0L, if (duration > 0L) duration else Int.MAX_VALUE.toLong())
    return ReceiverPut.Player(
        session_id = sessionId, playback_id = playbackId, timestamp = now, track = song.track(),
        duration = duration, position_as_of_timestamp = position, position = position,
        playback_speed = if (phase == WatchPhase.PLAYING) 1.0 else 0.0,
        // The session remains live while paused or buffering; neither advances the playhead.
        is_playing = true, is_paused = phase == WatchPhase.PAUSED, is_buffering = phase == WatchPhase.WAITING,
        options = ReceiverPut.Options(shuffle, repeat != RepeatMode.Off, repeat == RepeatMode.Track),
        restrictions = restrictions(),
        next_tracks = upcoming.asSequence().filter { it.playable }.take(QUEUE_LIMIT).map { it.track() }.toList()
    )
}

private val unsupported = listOf("not_supported")
private val unavailable = listOf("not_available")
private fun ReceiverState.restrictions(): ReceiverPut.Restrictions {
    val paused = phase == WatchPhase.PAUSED
    val moving = !busy && phase == WatchPhase.PLAYING
    val options = if (busy || phase == WatchPhase.WAITING) listOf("busy") else emptyList()
    return ReceiverPut.Restrictions(
        disallow_playing_reasons = unsupported,
        disallow_interrupting_playback_reasons = unsupported,
        disallow_transferring_playback_reasons = unsupported,
        disallow_seeking_reasons = unsupported,
        disallow_stopping_reasons = unsupported,
        disallow_setting_playback_speed_reasons = unsupported,
        disallow_inserting_into_next_tracks_reasons = unsupported,
        disallow_inserting_into_context_tracks_reasons = unsupported,
        disallow_reordering_in_next_tracks_reasons = unsupported,
        disallow_reordering_in_context_tracks_reasons = unsupported,
        disallow_removing_from_next_tracks_reasons = unsupported,
        disallow_removing_from_context_tracks_reasons = unsupported,
        disallow_pausing_reasons = if (paused) listOf("already_paused") else emptyList(),
        disallow_resuming_reasons = if (paused) emptyList() else listOf("not_paused"),
        disallow_skipping_prev_reasons = if (moving && canPrevious) emptyList() else unavailable,
        disallow_skipping_next_reasons = if (moving && canNext) emptyList() else unavailable,
        disallow_toggling_shuffle_reasons = options,
        disallow_toggling_repeat_context_reasons = options,
        disallow_toggling_repeat_track_reasons = options
    )
}

// SpotifyLibrarySong validates the 22-character catalog ID; remoteUri also requires playability.
private fun SpotifyLibrarySong.track() = ReceiverPut.Track(requireNotNull(remoteUri), buildMap {
    put("title", name.safeLabel(256))
    put("artist_name", artists.safeLabel(256))
    coverUrl?.takeIf(::isSpotifyCoverUrl)?.let { put("image_url", "spotify:image:${it.substringAfterLast('/')}") }
})

private val unsafeLabel = Regex("""(?i)://|www\.|(?:content|file|spotify|data):|@|\\|(?:^|\s)(?:\.\.?/|/\S)|\.(?:mp3|m4a|aac|wav|ogg|opus|flac|webm)\b""")

private fun String.safeLabel(limit: Int): String {
    val label = take(limit).filterNot { it.isISOControl() || it in '\u202a'..'\u202e' || it in '\u2066'..'\u2069' }
        .trim().dropLastWhile { it.isHighSurrogate() }
    return label.takeUnless(unsafeLabel::containsMatchIn).orEmpty()
}

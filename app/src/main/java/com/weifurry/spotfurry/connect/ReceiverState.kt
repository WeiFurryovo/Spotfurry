package com.weifurry.spotfurry.connect

import com.weifurry.spotfurry.data.spotify.SpotifyLibrarySong
import com.weifurry.spotfurry.data.spotify.isSpotifyCoverUrl
import com.weifurry.spotfurry.playback.WatchPhase
import com.weifurry.spotfurry.presentation.model.RepeatMode
import java.util.UUID
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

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
        fun unregister(id: String): ConnectRequest {
            require(validId.matches(id))
            return ConnectRequest("DELETE", "/connect-state/v1/devices/$id", null)
        }
    }
    init { require(validId.matches(id)) { "Invalid receiver ID" } }

    val name = name.safeLabel(64).ifBlank { "Spotfurry" }
    private val path = "/connect-state/v1/devices/$id"
    private val sessionId = UUID.randomUUID().toString()
    private var localSession: Long? = null
    var playbackId = ""
        private set
    private var messageId = 0L
    private val info = buildJsonObject {
        put("can_play", true)
        put("name", this@ReceiverDevice.name)
        put("device_type", "SMARTWATCH")
        put("device_id", id)
        putJsonObject("capabilities") {
            put("can_be_player", true)
            put("hidden", false)
            put("is_observable", true)
            put("is_controllable", true)
            put("command_acks", true)
            put("needs_full_player_state", true)
            put("supports_command_request", true)
            put("supports_set_options_command", true)
            put("supports_transfer_command", false)
            put("disable_volume", true)
            putJsonArray("supported_types") { add("audio/track") }
        }
    }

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
        val body = buildJsonObject {
            put("member_type", "CONNECT_STATE")
            put("put_state_reason", if (state == null) "NEW_DEVICE" else "PLAYER_STATE_CHANGED")
            put("is_active", state != null)
            put("client_side_timestamp", time)
            put("message_id", messageId)
            if (state != null) {
                put("started_playing_at", startedAt.coerceIn(0L, time))
                if (sender != null && sender != id && sender != "." && sender != ".." && senderId.matches(sender) &&
                    commandId != null && commandId in 0L..MAX_MESSAGE_ID) {
                    put("last_command_sent_by_device_id", sender)
                    put("last_command_message_id", commandId)
                }
            }
            putJsonObject("device") {
                put("device_info", info)
                if (state != null) put("player_state", state.player(time, sessionId, playbackId))
            }
        }
        return ConnectRequest("PUT", path, body.toString())
    }
}

private const val MAX_MESSAGE_ID = 0xffff_ffffL
private const val QUEUE_LIMIT = 8
private val senderId = Regex("[A-Za-z0-9._~-]{1,256}")

private fun ReceiverState.player(now: Long, sessionId: String, playbackId: String) = buildJsonObject {
    val duration = durationMs.takeIf { it in 1L..Int.MAX_VALUE.toLong() }
        ?: (song.durationMs ?: 0).coerceAtLeast(0).toLong()
    val position = positionMs.coerceIn(0L, if (duration > 0L) duration else Int.MAX_VALUE.toLong())
    put("session_id", sessionId)
    put("playback_id", playbackId)
    put("timestamp", now)
    put("track", song.track())
    put("duration", duration)
    put("position_as_of_timestamp", position)
    put("position", position)
    put("playback_speed", if (phase == WatchPhase.PLAYING) 1.0 else 0.0)
    // The session remains live while paused or buffering; neither advances the playhead.
    put("is_playing", true)
    put("is_paused", phase == WatchPhase.PAUSED)
    put("is_buffering", phase == WatchPhase.WAITING)
    putJsonObject("options") {
        put("shuffling_context", shuffle)
        put("repeating_context", repeat != RepeatMode.Off)
        put("repeating_track", repeat == RepeatMode.Track)
    }
    putJsonObject("restrictions") {
        fun block(action: String, reason: String = "not_supported") {
            putJsonArray("disallow_${action}_reasons") { add(reason) }
        }
        block("playing")
        block("interrupting_playback")
        block("transferring_playback")
        block("seeking")
        block("stopping")
        block("setting_playback_speed")
        block("inserting_into_next_tracks")
        block("inserting_into_context_tracks")
        block("reordering_in_next_tracks")
        block("reordering_in_context_tracks")
        block("removing_from_next_tracks")
        block("removing_from_context_tracks")
        if (phase == WatchPhase.PAUSED) block("pausing", "already_paused") else block("resuming", "not_paused")
        if (busy || phase != WatchPhase.PLAYING || !canPrevious) block("skipping_prev", "not_available")
        if (busy || phase != WatchPhase.PLAYING || !canNext) block("skipping_next", "not_available")
        if (busy || phase == WatchPhase.WAITING) {
            block("toggling_shuffle", "busy")
            block("toggling_repeat_context", "busy")
            block("toggling_repeat_track", "busy")
        }
    }
    putJsonArray("next_tracks") {
        upcoming.asSequence().filter { it.playable }.take(QUEUE_LIMIT).forEach { add(it.track()) }
    }
}

// SpotifyLibrarySong validates the 22-character catalog ID; remoteUri also requires playability.
private fun SpotifyLibrarySong.track() = buildJsonObject {
    put("uri", requireNotNull(remoteUri))
    putJsonObject("metadata") {
        put("title", name.safeLabel(256))
        put("artist_name", artists.safeLabel(256))
        coverUrl?.takeIf(::isSpotifyCoverUrl)?.let { put("image_url", "spotify:image:${it.substringAfterLast('/')}") }
    }
}

private val unsafeLabel = Regex("""(?i)://|www\.|(?:content|file|spotify|data):|@|\\|(?:^|\s)(?:\.\.?/|/\S)|\.(?:mp3|m4a|aac|wav|ogg|opus|flac|webm)\b""")

private fun String.safeLabel(limit: Int): String {
    val label = take(limit).filterNot { it.isISOControl() || it in '\u202a'..'\u202e' || it in '\u2066'..'\u2069' }
        .trim().dropLastWhile { it.isHighSurrogate() }
    return label.takeUnless(unsafeLabel::containsMatchIn).orEmpty()
}

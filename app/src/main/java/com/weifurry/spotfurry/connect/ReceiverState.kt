package com.weifurry.spotfurry.connect

import com.weifurry.spotfurry.data.spotify.SpotifyLibrarySong
import com.weifurry.spotfurry.data.spotify.isSpotifyCoverUrl
import com.weifurry.spotfurry.playback.WatchPhase
import com.weifurry.spotfurry.playplay.PlayPlayConstants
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
    /** Stable signature of everything other devices notice except live playhead extrapolation. */
    fun signature(): String = buildString {
        append(session).append('|').append(song.id).append('|').append(phase.name).append('|')
        append(durationMs).append('|').append(shuffle).append('|').append(repeat.name).append('|')
        append(canPrevious).append('|').append(canNext).append('|').append(busy)
        for (item in upcoming.asSequence().filter { it.playable }.take(QUEUE_LIMIT)) {
            append('|').append(item.id)
        }
    }

    override fun toString() = "ReceiverState"
}

/** One instance per connection. Wire payloads follow Flutify's ConnectStateDevice (librespot). */
internal class ReceiverDevice(val id: String, name: String) {
    companion object {
        private val validId = Regex("[0-9a-f]{40}")
        private const val PREFIX = "/connect-state/v1/devices/"
        private const val INACTIVE_SUFFIX = "/inactive?notify=false"
        private const val MAX_VOLUME = 65_535
        private const val SPIRC_VERSION = "3.2.6"
        private const val AUDIO_QUALITY_VERY_HIGH = 4

        fun isValidId(id: String) = validId.matches(id)
        fun matches(path: String) = path.startsWith(PREFIX) && validId.matches(path.removePrefix(PREFIX))
        fun matchesInactive(path: String): Boolean {
            if (!path.startsWith(PREFIX) || !path.endsWith(INACTIVE_SUFFIX)) return false
            val id = path.removePrefix(PREFIX).removeSuffix(INACTIVE_SUFFIX)
            return validId.matches(id)
        }

        fun deactivate(id: String): ConnectRequest {
            require(validId.matches(id))
            return ConnectRequest("PUT", "$PREFIX$id$INACTIVE_SUFFIX", null)
        }

        fun unregister(id: String): ConnectRequest {
            require(validId.matches(id))
            return ConnectRequest("DELETE", "$PREFIX$id", null)
        }
    }
    init { require(validId.matches(id)) { "Invalid receiver ID" } }

    val name = name.safeLabel(64).ifBlank { "Spotfurry" }
    private val path = "$PREFIX$id"
    private val sessionId = UUID.randomUUID().toString().replace("-", "")
    private var localSession: Long? = null
    var playbackId = ""
        private set
    private var messageId = 0L
    private val info = ReceiverPut.Info(
        can_play = true,
        volume = MAX_VOLUME,
        name = this.name,
        capabilities = ReceiverPut.Capabilities(
            can_be_player = true,
            gaia_eq_connect_id = true,
            is_observable = true,
            volume_steps = 0,
            supported_types = listOf("audio/track"),
            command_acks = true,
            hidden = false,
            disable_volume = true,
            supports_playlist_v2 = true,
            is_controllable = true,
            supports_transfer_command = false,
            supports_command_request = true,
            needs_full_player_state = true,
            supports_gzip_pushes = true,
            supports_set_options_command = true,
            supported_audio_quality = AUDIO_QUALITY_VERY_HIGH
        ),
        client_version = PlayPlayConstants.DESKTOP_VERSION,
        device_type = ReceiverPut.Type.SMARTWATCH,
        spirc_version = SPIRC_VERSION,
        device_id = id,
        client_id = PlayPlayConstants.SPOTIFY_CLIENT_ID
    )

    fun register(now: Long): ConnectRequest = encode(now)

    fun publish(
        state: ReceiverState, now: Long, startedAt: Long, sender: String? = null, commandId: Long? = null
    ): ConnectRequest {
        require(state.song.playable) { "Unplayable receiver track" }
        return encode(now, state, startedAt, sender, commandId)
    }

    fun deactivate(): ConnectRequest = deactivate(id)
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
        val activeStart = if (state == null) null else startedAt.coerceIn(0L, time)
        val playingFor = activeStart?.let { (time - it).coerceAtLeast(0L) }
        return ReceiverPut(
            device = ReceiverPut.Device(
                device_info = info,
                player_state = state?.player(time, sessionId, playbackId) ?: idlePlayer(time, sessionId)
            ),
            member_type = ReceiverPut.Member.CONNECT_STATE,
            is_active = state != null,
            put_state_reason = if (state == null) ReceiverPut.Reason.NEW_DEVICE else ReceiverPut.Reason.PLAYER_STATE_CHANGED,
            message_id = messageId,
            last_command_sent_by_device_id = if (receipt) sender else null,
            last_command_message_id = if (receipt) commandId else null,
            started_playing_at = activeStart,
            has_been_playing_for_ms = playingFor,
            client_side_timestamp = time
        ).request(path)
    }
}

private const val MAX_MESSAGE_ID = 0xffff_ffffL
private const val QUEUE_LIMIT = 8
private val senderId = Regex("[A-Za-z0-9._~-]{1,256}")

private fun idlePlayer(now: Long, sessionId: String) = ReceiverPut.Player(
    timestamp = now,
    context_restrictions = ReceiverPut.Empty(),
    play_origin = ReceiverPut.Empty(),
    is_system_initiated = true,
    options = ReceiverPut.Options(),
    restrictions = ReceiverPut.Restrictions(),
    suppressions = ReceiverPut.Empty(),
    session_id = sessionId,
    queue_revision = queueRevision(emptyList())
)

private fun ReceiverState.player(now: Long, sessionId: String, playbackId: String): ReceiverPut.Player {
    val duration = durationMs.takeIf { it in 1L..Int.MAX_VALUE.toLong() }
        ?: (song.durationMs ?: 0).coerceAtLeast(0).toLong()
    val position = positionMs.coerceIn(0L, if (duration > 0L) duration else Int.MAX_VALUE.toLong())
    val contextUri = requireNotNull(song.remoteUri)
    val nextTracks = upcoming.asSequence()
        .filter { it.playable }
        .take(QUEUE_LIMIT)
        .mapIndexed { index, item -> item.track("c${index + 1}", contextUri) }
        .toList()
    return ReceiverPut.Player(
        timestamp = now,
        context_uri = contextUri,
        context_url = "context://$contextUri",
        context_restrictions = ReceiverPut.Empty(),
        play_origin = ReceiverPut.Empty(),
        index = ReceiverPut.ContextIndex(track = 0),
        track = song.track("c0", contextUri),
        playback_id = playbackId,
        playback_speed = if (phase == WatchPhase.PLAYING) 1.0 else 0.0,
        position_as_of_timestamp = position,
        duration = duration,
        // A paused player still counts as "playing" in Spotify Connect:
        // `is_paused` and `playback_speed` distinguish pause from audible playback.
        is_playing = true,
        is_paused = phase == WatchPhase.PAUSED,
        is_buffering = phase == WatchPhase.WAITING,
        is_system_initiated = false,
        options = ReceiverPut.Options(shuffle, repeat != RepeatMode.Off, repeat == RepeatMode.Track),
        restrictions = restrictions(),
        suppressions = ReceiverPut.Empty(),
        next_tracks = nextTracks,
        session_id = sessionId,
        queue_revision = queueRevision(nextTracks.map { it.uri })
    )
}

/** FNV-1a 32-bit hash over upcoming track URIs, matching Flutify `DevicePlayerState.queueRevision`. */
internal fun queueRevision(nextUris: List<String>): String {
    var hash = 0x811c9dc5L
    for (uri in nextUris) {
        for (i in uri.indices) {
            hash = ((hash xor uri[i].code.toLong()) * 0x01000193L) and 0xffffffffL
        }
        hash = ((hash xor 0x2cL) * 0x01000193L) and 0xffffffffL
    }
    return hash.toString()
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
        disallow_peeking_prev_reasons = if (moving && canPrevious) emptyList() else unavailable,
        disallow_skipping_prev_reasons = if (moving && canPrevious) emptyList() else unavailable,
        disallow_skipping_next_reasons = if (moving && canNext) emptyList() else unavailable,
        disallow_toggling_shuffle_reasons = options,
        disallow_toggling_repeat_context_reasons = options,
        disallow_toggling_repeat_track_reasons = options
    )
}

// SpotifyLibrarySong validates the 22-character catalog ID; remoteUri also requires playability.
private fun SpotifyLibrarySong.track(uid: String, contextUri: String) = ReceiverPut.Track(
    uri = requireNotNull(remoteUri),
    uid = uid,
    metadata = buildMap {
        put("context_uri", contextUri)
        put("entity_uri", contextUri)
        put("title", name.safeLabel(256))
        put("artist_name", artists.safeLabel(256))
        coverUrl?.takeIf(::isSpotifyCoverUrl)?.let { put("image_url", "spotify:image:${it.substringAfterLast('/')}") }
    },
    provider = "context"
)

private val unsafeLabel = Regex("""(?i)://|www\.|(?:content|file|spotify|data):|@|\\|(?:^|\s)(?:\.\.?/|/\S)|\.(?:mp3|m4a|aac|wav|ogg|opus|flac|webm)\b""")

private fun String.safeLabel(limit: Int): String {
    val label = take(limit).filterNot { it.isISOControl() || it in '\u202a'..'\u202e' || it in '\u2066'..'\u2069' }
        .trim().dropLastWhile { it.isHighSurrogate() }
    return label.takeUnless(unsafeLabel::containsMatchIn).orEmpty()
}

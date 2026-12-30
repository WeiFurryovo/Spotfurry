package com.weifurry.spotfurry.connect

import com.weifurry.spotfurry.data.spotify.SpotifyLibrarySong
import com.weifurry.spotfurry.data.spotify.SpotifyPlaybackSnapshot
import com.weifurry.spotfurry.data.spotify.SpotifyRepeatMode
import com.weifurry.spotfurry.data.spotify.isSpotifyCoverUrl
import com.weifurry.spotfurry.data.spotify.spotifyEntityPage
import com.weifurry.spotfurry.data.spotify.spotifyTrackPage
import com.weifurry.spotfurry.playback.DeviceCheck
import com.weifurry.spotfurry.playback.RemoteDevice
import kotlin.math.roundToLong
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull

internal class ConnectDevice(
    val id: String,
    val name: String,
    val active: Boolean,
    val controllable: Boolean,
    val volumePercent: Int? = null
) {
    override fun toString() = "ConnectDevice"
}

/** Evidence for the receiver's first active PUT. This never supplies a remote-control target. */
internal enum class ActivationCheck {
    READY, QUIET_HISTORY, OCCUPIED, INVALID_ID, CONFLICT, MISSING, FILTERED,
    UNKNOWN_TRACK, PLAYING, BUFFERING, INVALID_STATE, BLOCKED
}

/** A single account snapshot. Don't retain the wire payload, or merge a previous player's state into it. */
internal class ConnectCluster private constructor(
    val timestampMs: Long,
    val devices: List<ConnectDevice>,
    val check: DeviceCheck,
    val allowsPlay: Boolean,
    // Not playing can also mean buffering, stopped or missing state. Only a real pause is resumable.
    val explicitlyPaused: Boolean,
    // A missing/ambiguous device is not permission to displace a playing or buffering session.
    val activation: ActivationCheck,
    val playbackId: String?,
    val upcoming: List<SpotifyLibrarySong>,
    private val reported: SpotifyPlaybackSnapshot?,
    private val durationMs: Long,
    private val serverDeltaMs: Long,
    private val speed: Double
) {
    val playback: SpotifyPlaybackSnapshot? = playbackAt(0L)

    /** elapsedMs is the monotonic time since receipt, not the watch's wall clock. */
    fun playbackAt(elapsedMs: Long): SpotifyPlaybackSnapshot? {
        val item = reported ?: return null
        val position = item.positionMs ?: return item
        if (!item.isPlaying || speed == 0.0 || position == durationMs) return item
        // A future player timestamp must not rewind. Bound the increment before adding it to the position.
        val delta = (serverDeltaMs.toDouble() + elapsedMs.coerceAtLeast(0L)).coerceAtLeast(0.0)
        val increment = (delta * speed).roundToLong().coerceAtMost(durationMs - position)
        if (increment == 0L) return item
        val now = position + increment
        return item.copy(positionMs = now, progress = now.toFloat() / durationMs)
    }

    val activeId: String? get() = devices.firstOrNull()?.takeIf { it.active }?.id

    /** A just-unregistered receiver can linger in an observer snapshot. Never remote ourselves. */
    fun forObserver(): ConnectCluster {
        val others = devices.filterNot { LocalReceiverIds.contains(it.id) }
        if (others.size == devices.size) return this
        if (activeId != null && others.none { it.active }) {
            return ConnectCluster(timestampMs, others, DeviceCheck.Unconfirmed, false, false, ActivationCheck.MISSING,
                null, emptyList(), null, 0L, 0L, 0.0)
        }
        return ConnectCluster(timestampMs, others, check, allowsPlay, explicitlyPaused, activation,
            playbackId, upcoming, reported, durationMs, serverDeltaMs, speed)
    }

    override fun toString() = "ConnectCluster"

    companion object {
        fun parse(root: JsonObject): ConnectCluster {
            val body = if ("cluster" in root) requireNotNull(root.obj("cluster")) else root
            require("error" !in root && "error" !in body)
            val records = requireNotNull(body.obj("devices"))
            val player = body.obj("player_state")
            require(player != null || body["player_state"] == null || body["player_state"] == JsonNull)
            val timestamp = body.positive("server_timestamp_ms") ?: body.positive("timestamp") ?: 0L
            val track = player?.obj("track")
            val disallowed = buildSet {
                addRestrictions(player, "restrictions")
                addRestrictions(player, "context_restrictions")
                addRestrictions(track, "restrictions")
            }
            val (devices, check, ambiguity) = records.readDevices(body, "remote_control" in disallowed)
            val active = devices.firstOrNull()?.takeIf { it.active }
            val song = if (active != null) track?.song() else null
            val duration = player?.duration() ?: song?.durationMs?.toLong() ?: 0L
            val snapshot = if (song != null && player != null && active != null && track != null) {
                player.snapshot(song, track, active, (check as? DeviceCheck.Active)?.device, duration, disallowed)
            } else null
            val upcoming = if (active != null) {
                (player?.get("next_tracks") as? JsonArray).orEmpty().asSequence()
                    .mapNotNull { (it as? JsonObject)?.song() }.take(MAX_UPCOMING).toList()
            } else emptyList()
            val asOf = player?.positive("timestamp")
            val delta = if (timestamp > 0L && asOf != null && "position_as_of_timestamp" in player) {
                timestamp - asOf
            } else 0L
            val speed = if (player == null || "playback_speed" !in player) 1.0 else {
                (player["playback_speed"] as? JsonPrimitive)?.doubleOrNull
                    ?.takeIf { it.isFinite() && it >= 0.0 } ?: 0.0
            }
            val allowsPlay = check is DeviceCheck.Active && "playing" !in disallowed &&
                "interrupting_playback" !in disallowed
            val paused = player?.flag("is_paused") == true && !player.denies("is_buffering")
            val activation = when {
                ambiguity != null -> ambiguity
                check == DeviceCheck.Inactive -> player.inactiveCheck(disallowed)
                allowsPlay && paused -> ActivationCheck.READY
                else -> ActivationCheck.OCCUPIED
            }
            return ConnectCluster(timestamp, devices, check, allowsPlay, paused, activation,
                player?.text("playback_id"), upcoming, snapshot, duration, delta, speed)
        }
    }
}

private const val MAX_DEVICES = 32
private const val MAX_UPCOMING = 20
private val safeId = Regex("[A-Za-z0-9._~-]{1,256}")

// A cached track is not evidence of audible playback or of an idle account. Only an
// explicit pause/stop can qualify it, and the receiver still verifies its own listing.
private fun JsonObject?.inactiveCheck(disallowed: Set<String>): ActivationCheck {
    if (this == null) return ActivationCheck.READY
    if ("remote_control" in disallowed || "playing" in disallowed || "interrupting_playback" in disallowed) {
        return ActivationCheck.BLOCKED
    }
    fun malformed(key: String): Boolean {
        val value = this[key] ?: return false
        return value !is JsonPrimitive || value.isString || value.booleanOrNull == null
    }
    if (malformed("is_paused") || malformed("is_playing") || malformed("is_buffering") ||
        ("track" in this && this["track"] != JsonNull && obj("track") == null)) return ActivationCheck.INVALID_STATE
    if (flag("is_buffering") == true) return ActivationCheck.BUFFERING
    val playing = flag("is_playing")
    val paused = flag("is_paused") == true
    if (playing == true && !paused) return ActivationCheck.PLAYING
    if (obj("track") == null && playing != true) return ActivationCheck.READY
    return if (paused || playing == false) ActivationCheck.QUIET_HISTORY else ActivationCheck.UNKNOWN_TRACK
}

private fun JsonObject.readDevices(
    body: JsonObject, remoteBlocked: Boolean
): Triple<List<ConnectDevice>, DeviceCheck, ActivationCheck?> {
    val requested = body.text("active_device_id").orEmpty()
    val invalidId = "active_device_id" in body && body.text("active_device_id") == null
    var conflict = false
    var ambiguousRecord = false
    var seen = false
    var active: ConnectDevice? = null
    val others = linkedMapOf<String, ConnectDevice>()
    // Inspect the entire map for conflicting claims, even after the watch's display limit is reached.
    for ((key, entry) in this) {
        if (entry !is JsonObject) {
            ambiguousRecord = true
            if (requested.isNotEmpty() && key == requested) conflict = true
            continue
        }
        val info = entry
        val id = if ("device_id" in info) info.text("device_id") else key
        // A receiver must not obtain a grant through an alias or an incomplete record,
        // including one the observer UI would normally omit.
        if (key != id || "device_info" in info || (info["is_active"] as? JsonPrimitive)?.isString == true) {
            ambiguousRecord = true
        }
        val selected = requested.isNotEmpty() && requested == id
        if (key == requested && !selected && requested.isNotEmpty()) conflict = true
        if ("is_active" in info && info.flag("is_active") != selected) conflict = true
        if (selected) {
            if (seen) conflict = true
            seen = true
        } else if (others.size >= MAX_DEVICES || id in others) continue
        if (id == null || !safeId.matches(id) || id == "." || id == "..") continue
        if (key.startsWith("hobs_", true) || id.startsWith("hobs_", true)) continue
        val device = info.device(id, selected, selected && remoteBlocked) ?: continue
        if (selected) active = device else others[id] = device
    }
    if (invalidId || conflict) active = null
    val check = when {
        invalidId || conflict -> DeviceCheck.Unconfirmed
        requested.isEmpty() -> DeviceCheck.Inactive
        active == null -> DeviceCheck.Unconfirmed
        !active.controllable -> DeviceCheck.Restricted
        else -> DeviceCheck.Active(RemoteDevice(active.id, active.name))
    }
    val ambiguity = when {
        conflict || ambiguousRecord -> ActivationCheck.CONFLICT
        invalidId -> ActivationCheck.INVALID_ID
        requested.isNotEmpty() && !seen -> ActivationCheck.MISSING
        requested.isNotEmpty() && active == null -> ActivationCheck.FILTERED
        else -> null
    }
    val devices = buildList {
        if (active != null) add(active)
        addAll(others.values.take(MAX_DEVICES - size))
    }
    return Triple(devices, check, ambiguity)
}

private fun JsonObject.device(id: String, active: Boolean, blocked: Boolean): ConnectDevice? {
    val caps = obj("capabilities")
    if (caps == null && "capabilities" in this) return null
    if (denies("is_offline") || denies("hidden") || denies("is_hidden") ||
        caps?.denies("hidden") == true || denies("is_observer") ||
        caps?.denies("is_observer") == true || text("device_type").equals("OBSERVER", ignoreCase = true)) return null
    // Being able to play audio is not itself permission to accept remote commands.
    val allowed = !blocked && caps?.flag("is_controllable") == true && permits("is_controllable") &&
        !denies("is_restricted") && permits("can_play") && caps.permits("can_be_player") &&
        !caps.denies("connect_disabled") && !caps.denies("restrict_to_local") && !reasons("disallow_playback_reasons")
    val volume = if (allowed && caps.positive("volume_steps") != null && !caps.denies("disable_volume") &&
        permits("supports_volume")) {
        number("volume")?.takeIf { it in 0L..65535L }?.let { ((it * 100L + 32767L) / 65535L).toInt() }
    } else null
    return ConnectDevice(id, label("name", 80).ifBlank { "Spotify 设备" }, active, allowed, volume)
}

// Keep only action names understood by the player, never arbitrary server reason strings.
private val actions = listOf(
    "pausing", "resuming", "seeking", "skipping_prev", "skipping_next", "toggling_shuffle",
    "toggling_repeat_context", "toggling_repeat_track", "remote_control", "playing", "interrupting_playback"
)

private fun MutableSet<String>.addRestrictions(source: JsonObject?, field: String) {
    if (source == null || field !in source) return
    val limits = source.obj(field)
    if (limits == null) add("remote_control")
    else for (action in actions) if (limits.reasons("disallow_${action}_reasons")) add(action)
}

private fun JsonObject.snapshot(
    song: SpotifyLibrarySong,
    track: JsonObject,
    device: ConnectDevice,
    target: RemoteDevice?,
    durationMs: Long,
    disallowed: Set<String>
): SpotifyPlaybackSnapshot {
    val position = (if ("position_as_of_timestamp" in this) number("position_as_of_timestamp") else number("position"))
        ?.takeIf { durationMs > 0 && it >= 0 }?.coerceAtMost(durationMs)
    val options = obj("options")
    fun page(kind: String): String? {
        val uri = track.obj("metadata")?.text("${kind}_uri") ?: track.text("${kind}_uri") ?: return null
        val prefix = "spotify:$kind:"
        return if (uri.startsWith(prefix)) spotifyEntityPage(kind, uri.removePrefix(prefix)) else null
    }
    return SpotifyPlaybackSnapshot(
        id = song.id,
        title = song.name.ifBlank { "未知歌曲" },
        artist = song.artists.ifBlank { "Spotify" },
        durationSeconds = (durationMs / 1000L).toInt(),
        progress = position?.let { it.toFloat() / durationMs },
        positionMs = position,
        restricted = !device.controllable,
        isPlaying = flag("is_playing") == true && !denies("is_paused") && !denies("is_buffering"),
        shuffleEnabled = options?.flag("shuffling_context") == true,
        repeatMode = when {
            options?.flag("repeating_track") == true -> SpotifyRepeatMode.Track
            options?.flag("repeating_context") == true -> SpotifyRepeatMode.Context
            else -> SpotifyRepeatMode.Off
        },
        volumePercent = device.volumePercent,
        deviceName = device.name,
        disallowed = disallowed,
        coverUrl = song.coverUrl,
        webUrl = song.webUrl,
        target = target,
        albumUrl = page("album"),
        artistUrl = page("artist")
    )
}

private val imageFields = listOf("image_url", "image_large_url", "image_xlarge_url", "image_small_url")
private val excluded = listOf("hidden", "is_hidden", "is_advertisement", "is_ad", "is_local")
private val excludedProviders = setOf("ad", "ads", "advertisement", "delimiter")
private val emptyMetadata = JsonObject(emptyMap())

private fun JsonObject.song(): SpotifyLibrarySong? {
    val uri = text("uri") ?: return null
    if (spotifyTrackPage(null, uri, text("type")) == null) return null
    val metadata = obj("metadata") ?: if ("metadata" in this) return null else emptyMetadata
    if (excluded.any { denies(it) || metadata.denies(it) }) return null
    if (text("provider")?.lowercase() in excludedProviders) return null
    val cover = imageFields.firstNotNullOfOrNull { key ->
        val value = metadata.text(key) ?: return@firstNotNullOfOrNull null
        val url = if (value.startsWith("spotify:image:")) {
            "https://i.scdn.co/image/${value.removePrefix("spotify:image:")}"
        } else value
        url.takeIf(::isSpotifyCoverUrl)
    }
    val artists = buildList {
        add(metadata.label("artist_name").ifBlank { metadata.label("artist") })
        for (i in 1..5) {
            val next = metadata.label("artist_name:$i")
            if (next.isBlank()) break
            add(next)
        }
    }.filter(String::isNotBlank).joinToString(" / ")
    return SpotifyLibrarySong(
        id = uri.substringAfterLast(':'),
        name = metadata.label("title").ifBlank { metadata.label("name") },
        artists = artists,
        playable = metadata.permits("is_playable") && permits("is_playable") && !reasons("disallow_reasons") &&
            obj("restrictions")?.reasons("disallow_playing_reasons") != true,
        coverUrl = cover,
        durationMs = metadata.duration()?.toInt()
    )
}

private fun JsonObject.obj(key: String) = this[key] as? JsonObject
private fun JsonObject.text(key: String) = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content
private fun JsonObject.label(key: String, max: Int = 256) = text(key).orEmpty().take(max).filterNot(Char::isISOControl).trim()
private fun JsonObject.number(key: String) = (this[key] as? JsonPrimitive)?.longOrNull
private fun JsonObject.positive(key: String) = number(key)?.takeIf { it > 0L }
private fun JsonObject.duration() = (positive("duration") ?: positive("duration_ms"))?.takeIf { it <= Int.MAX_VALUE }
private fun JsonObject.flag(key: String) = (this[key] as? JsonPrimitive)?.booleanOrNull
// An absent optional field is neutral, a malformed one never grants a capability.
private fun JsonObject.denies(key: String) = key in this && flag(key) != false
private fun JsonObject.permits(key: String) = key !in this || flag(key) == true
private fun JsonObject.reasons(key: String) = key in this && (this[key] as? JsonArray)?.isEmpty() != true

package com.weifurry.spotfurry.connect

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.Response

/** Fixed categories only. A field mentioned in an error isn't proof of the cause. */
internal enum class UploadHint(val tag: String) {
    TIME("T"), INSTANCE("I"), TRACK("K"), OPTIONS("O"), RESTRICTIONS("R"),
    DEVICE("D"), COMMAND("C"), FORMAT("F"), PLAYER("P")
}

// Distinguish a 400 on this PUT from an error delivered by the event channel.
internal class UploadRejected(val hint: UploadHint?) : Exception()

private const val HINT_LIMIT = 4096L

/** Callback thread only. No response text, server message, identifier or parsing exception
 * reaches the service, storage or settings. Never convert a rejected PUT to retryable I/O. */
internal fun Response.uploadRejection(): UploadRejected {
    val hint = try {
        val bytes = peekBody(HINT_LIMIT + 1).use { it.bytes() }
        if (bytes.size > HINT_LIMIT || bytes.isEmpty()) null
        else uploadHint(bytes.decodeToString(throwOnInvalidSequence = true))
    } catch (_: Exception) {
        null
    }
    return UploadRejected(hint)
}

private val terms = Regex("[a-zA-Z_]+")

private fun uploadHint(text: String): UploadHint? {
    val root = DealerFrame.parseObject(text) ?: return null
    val error = root["error"] as? JsonObject
    val fields = listOfNotNull(error?.get("field"), root["field"], error?.get("reason"), root["reason"],
        error?.get("message"), root["message"], root["error_type"], root["error"])
    for (field in fields) {
        if (field !is JsonPrimitive || !field.isString) continue
        var hint: UploadHint? = null
        for (term in terms.findAll(field.content)) {
            hint = when (term.value.lowercase()) {
                "timestamp", "started_playing_at", "client_side_timestamp", "duration", "position",
                "position_as_of_timestamp" -> UploadHint.TIME
                "playback_id", "session_id" -> UploadHint.INSTANCE
                "track", "next_tracks", "metadata", "context_uri", "track_uri" -> UploadHint.TRACK
                "options", "playback_speed" -> UploadHint.OPTIONS
                "restrictions" -> UploadHint.RESTRICTIONS
                "device_id", "capabilities", "device_info", "is_active" -> UploadHint.DEVICE
                "message_id", "last_command_message_id", "last_command_sent_by_device_id" -> UploadHint.COMMAND
                "protobuf", "json", "parse", "decode", "malformed" -> UploadHint.FORMAT
                "player_state" -> UploadHint.PLAYER
                else -> hint
            }
        }
        if (hint != null) return hint
    }
    return null
}

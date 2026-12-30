package com.weifurry.spotfurry.connect

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

internal sealed interface ReceiverAction {
    data object Pause : ReceiverAction
    data object Resume : ReceiverAction
    data object Next : ReceiverAction
    data object Previous : ReceiverAction
    data class Options(
        val shuffle: Boolean? = null,
        val context: Boolean? = null,
        val track: Boolean? = null
    ) : ReceiverAction
}

/** A valid envelope can still have a rejected command. Retain only what is needed to route and reply. */
internal class ReceiverRequest(
    val key: String,
    val sender: String,
    val messageId: Long,
    val action: ReceiverAction?,
    val target: String? = null
) {
    fun reply(success: Boolean): String = buildJsonObject {
        put("type", "reply")
        put("key", key)
        putJsonObject("payload") { put("success", success) }
    }.toString()

    override fun toString() = "ReceiverRequest"

    companion object {
        fun parse(key: String, frame: JsonObject, body: JsonObject): ReceiverRequest? {
            val sender = body.deviceId("sent_by_device_id") ?: return null
            val id = body["message_id"] as? JsonPrimitive ?: return null
            if (id.isString) return null
            val messageId = id.content.toUIntOrNull()?.toLong() ?: return null
            val command = body["command"] as? JsonObject
            var target: String? = null
            // An alias is not a device ID. All explicit destination IDs must agree.
            for (source in listOfNotNull(frame, frame["payload"] as? JsonObject, body, command)) {
                if ("target_device_id" !in source) continue
                val device = source.deviceId("target_device_id") ?: return null
                if (target != null && target != device) return null
                target = device
            }
            return ReceiverRequest(key, sender, messageId, command?.action(), target)
        }
    }
}

private val safeDeviceId = Regex("[A-Za-z0-9._~-]{1,256}")

private fun JsonObject.text(name: String): String? = (this[name] as? JsonPrimitive)?.takeIf { it.isString }?.content
private fun JsonObject.deviceId(name: String) = text(name)?.takeIf { it != "." && it != ".." && safeDeviceId.matches(it) }
private fun JsonElement?.flag() = (this as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull

private fun JsonObject.action(): ReceiverAction? {
    val endpoint = text("endpoint") ?: return null
    // Allow only the defined arguments and inert metadata. In particular, never turn
    // a targeted skip (track, URI, nested options, etc.) into a relative skip.
    for ((name, field) in this) {
        when (name) {
            "endpoint", "target_device_id", "target_alias_id" -> Unit
            "logging_params", "play_origin" -> if (field !is JsonObject) return null
            "value" -> if (endpoint == "set_options" || field.flag() == null) return null
            "shuffling_context", "repeating_context", "repeating_track" ->
                if (endpoint != "set_options" || field.flag() == null) return null
            else -> return null
        }
    }
    val value = this["value"].flag()
    if (value != null) return when (endpoint) {
        "set_shuffling_context" -> ReceiverAction.Options(shuffle = value)
        "set_repeating_context" -> ReceiverAction.Options(context = value)
        "set_repeating_track" -> ReceiverAction.Options(track = value)
        else -> null
    }
    return when (endpoint) {
        "pause" -> ReceiverAction.Pause
        "resume" -> ReceiverAction.Resume
        "skip_next" -> ReceiverAction.Next
        "skip_prev" -> ReceiverAction.Previous
        "set_options" -> ReceiverAction.Options(
            shuffle = this["shuffling_context"].flag(),
            context = this["repeating_context"].flag(),
            track = this["repeating_track"].flag()
        ).takeIf { it.shuffle != null || it.context != null || it.track != null }
        else -> null
    }
}

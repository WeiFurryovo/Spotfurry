package com.weifurry.spotfurry.connect

import com.weifurry.spotfurry.presentation.model.RepeatMode
import com.weifurry.spotfurry.presentation.player.RemoteCommand
import kotlin.math.roundToInt
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/** Relative path and payload only. Keep device IDs and track URIs out of toString(). */
internal class ConnectRequest(
    val method: String, val path: String, val body: String?, val playerBytes: ByteArray? = null
) {
    init {
        if (playerBytes != null) require(body == null && method == "PUT" &&
            ReceiverDevice.matches(path) && playerBytes.isNotEmpty())
    }
}

/** Pure encoder. The caller must select an active, controllable device on the authorized account. */
internal object ConnectRequests {
    private const val BASE = "/connect-state/v1"
    private val observerId = Regex("hobs_[0-9a-f]{40}")
    private val deviceId = Regex("[A-Za-z0-9._~-]{1,256}")
    private val trackUri = Regex("spotify:track:[A-Za-z0-9]{22}")

    private val registration = buildJsonObject {
        put("member_type", "CONNECT_STATE")
        putJsonObject("device") {
            putJsonObject("device_info") {
                putJsonObject("capabilities") {
                    put("can_be_player", false)
                    put("hidden", true)
                    put("needs_full_player_state", true)
                }
            }
        }
    }.toString()

    fun register(observer: String): ConnectRequest =
        ConnectRequest("PUT", "$BASE/devices/${checkedObserver(observer)}", registration)

    fun unregister(observer: String): ConnectRequest =
        ConnectRequest("DELETE", "$BASE/devices/${checkedObserver(observer)}", null)

    fun command(observer: String, target: String, action: RemoteCommand): ConnectRequest {
        val route = route(observer, target)
        return when (action) {
            is RemoteCommand.Play -> player(route, if (action.enabled) "resume" else "pause")
            RemoteCommand.Previous -> player(route, "skip_prev")
            RemoteCommand.Next -> player(route, "skip_next")
            is RemoteCommand.Shuffle -> player(route, "set_shuffling_context") {
                put("value", action.enabled)
            }
            is RemoteCommand.Repeat -> player(route, "set_options") {
                // Single-track repeat keeps the context loop enabled as well.
                put("repeating_context", action.value != RepeatMode.Off)
                put("repeating_track", action.value == RepeatMode.Track)
            }
            is RemoteCommand.Volume -> {
                val level = (action.value.coerceIn(0, 100) * 65_535 / 100.0).roundToInt()
                val body = buildJsonObject { put("volume", level) }
                ConnectRequest("PUT", "$BASE/connect/volume/$route", body.toString())
            }
        }
    }

    fun play(observer: String, target: String, uri: String): ConnectRequest {
        require(trackUri.matches(uri)) { "Invalid track URI" }
        return player(route(observer, target), "play") {
            putJsonObject("context") {
                put("uri", "")
                put("url", "")
                putJsonObject("metadata") {}
                putJsonArray("pages") {
                    addJsonObject {
                        putJsonArray("tracks") { addJsonObject { put("uri", uri) } }
                    }
                }
            }
            putJsonObject("play_origin") {}
            putJsonObject("options") {
                put("license", "on-demand")
                putJsonObject("skip_to") {
                    put("track_uri", uri)
                    put("track_index", 0)
                }
                putJsonObject("player_options_override") {}
            }
        }
    }

    private fun player(
        route: String,
        endpoint: String,
        fields: JsonObjectBuilder.() -> Unit = {}
    ): ConnectRequest {
        val body = buildJsonObject {
            putJsonObject("command") {
                put("endpoint", endpoint)
                fields()
            }
        }
        return ConnectRequest("POST", "$BASE/player/command/$route", body.toString())
    }

    private fun checkedObserver(observer: String): String {
        require(observerId.matches(observer)) { "Invalid observer ID" }
        return observer
    }

    private fun route(observer: String, target: String): String {
        require(deviceId.matches(target) && target != "." && target != ".." && !observerId.matches(target)) {
            "Invalid target device ID"
        }
        return "from/${checkedObserver(observer)}/to/$target"
    }
}

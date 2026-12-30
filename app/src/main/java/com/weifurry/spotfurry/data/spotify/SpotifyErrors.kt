package com.weifurry.spotfurry.data.spotify

import com.weifurry.spotfurry.playplay.PlaylistScanException
import com.weifurry.spotfurry.playplay.PlaylistScanReason
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

internal const val READ_PLAYBACK = "user-read-playback-state"
internal const val CONTROL_PLAYBACK = "user-modify-playback-state"
internal enum class Denial { SCOPE, ALLOWLIST, DEVICE, PREMIUM, CONTEXT, UNKNOWN }

// Spotify User Management documents a plain-text 403, not a JSON API error.
// Match the whole message only. A generic denial does not identify an account problem.
private const val ALLOWLIST_ERROR =
    "Check settings on https://developer.spotify.com/dashboard, the user may not be registered."

// Only return an allowlisted category. Never keep the raw endpoint error text.
internal fun denialFor(body: String, challenge: String?): Denial {
    if (challenge?.contains("insufficient_scope", true) == true) return Denial.SCOPE
    if (body.trim().equals(ALLOWLIST_ERROR, ignoreCase = true)) return Denial.ALLOWLIST
    val obj = runCatching { (Json.parseToJsonElement(body) as? JsonObject)?.get("error") as? JsonObject }.getOrNull()
    val reason = (obj?.get("reason") as? JsonPrimitive)?.content.orEmpty().uppercase()
    val message = (obj?.get("message") as? JsonPrimitive)?.content.orEmpty().lowercase()
    return when {
        "insufficient client scope" in message || "insufficient_scope" in message -> Denial.SCOPE
        reason == "PREMIUM_REQUIRED" || "premium required" in message -> Denial.PREMIUM
        reason.startsWith("DEVICE_") || "device not controllable" in message -> Denial.DEVICE
        reason in setOf("RESTRICTION_VIOLATED", "CONTEXT_DISALLOW", "NO_NEXT_TRACK", "NO_PREV_TRACK", "ENDLESS_CONTEXT", "NO_SPECIFIC_TRACK", "ALREADY_PLAYING", "ALREADY_PAUSED") || "restriction violated" in message -> Denial.CONTEXT
        else -> Denial.UNKNOWN
    }
}

internal fun Throwable.connectDeviceHint(): String =
    if (this is SpotifyApiException && statusCode == 403 && denial == Denial.UNKNOWN) {
        "Spotify 拒绝读取设备列表（403）"
    } else spotifyHint()

internal fun Throwable.spotifyAlbumHint(): String = when {
    this is SpotifySessionException && reason == "LOGIN" -> "请登录 Spotify 账号查看收藏专辑"
    this is SpotifySessionException && reason == "SCOPE" -> "缺少音乐库读取权限，请重新授权"
    this is SpotifyApiException && statusCode == 403 && denial == Denial.UNKNOWN -> "Spotify 拒绝读取专辑（403）"
    this is SpotifyApiException && statusCode == 404 -> "专辑不存在或已不可用"
    else -> spotifyLibraryHint()
}

internal fun Throwable.spotifyLibraryHint(): String = when {
    this is PlaylistScanException ->
        if (stats.reason == PlaylistScanReason.PAGE_LIMIT) "歌单扫描已达上限，未能确认本页"
        else "歌单目录不完整，请刷新或查看音乐库诊断"
    this is SpotifySessionException && reason == "LOCAL_UNAVAILABLE" -> "本机音乐库不可用，请检查本机授权"
    this is SpotifySessionException && reason == "HASH_STALE" -> "本机接口签名已过期，请更新应用"
    this is SpotifySessionException && reason == "DATA" -> "音乐库数据格式异常，请稍后刷新"
    this is SpotifyApiException && statusCode == 404 -> "音乐库内容不存在或已不可用"
    this is SpotifyApiException && statusCode == 403 && denial == Denial.UNKNOWN ->
        "无法访问此内容（403），请检查账号和歌单访问权限"
    else -> spotifyHint()
}

internal fun Throwable.spotifyHint(): String {
    val chain = generateSequence(this) { it.cause }.take(8).toList()
    val session = chain.filterIsInstance<SpotifySessionException>().firstOrNull()
    val api = chain.filterIsInstance<SpotifyApiException>().firstOrNull()
    return when {
        session?.reason in setOf("LOGIN", "EXPIRED") || api?.statusCode == 401 -> "登录已失效，请扫码授权"
        session?.reason == "DEVICE_CHANGED" -> "播放设备已变化，请重新确认"
        session?.reason == "CHANGED" -> "账号已切换，请重试"
        session?.reason == "STORAGE" -> "手表安全存储不可用，请稍后重试"
        session?.reason == "LOCAL_UNAVAILABLE" -> "本机音乐库不可用，请检查本机授权"
        session?.reason == "HASH_STALE" -> "本机接口签名已过期，请更新应用"
        session?.reason == "SCOPE" || api?.denial == Denial.SCOPE -> "缺少此功能的授权，请在账号页重新授权"
        session?.reason == "OAUTH" -> "授权未完成，请检查配对配置后重试"
        session?.reason == "RATE_LIMIT" || api?.statusCode == 429 -> "请求过多，请稍后重试"
        api?.statusCode == 404 -> "未找到目标或没有活跃设备"
        api?.statusCode == 403 -> when (api.denial) {
            Denial.ALLOWLIST -> "请核对应用的用户允许名单（403）"
            Denial.PREMIUM -> "Spotify 要求 Premium，请确认登录账号"
            Denial.CONTEXT -> "当前播放内容不支持此操作"
            Denial.DEVICE -> "当前设备不支持此操作"
            else -> "Spotify 拒绝此操作（403）"
        }
        api != null -> "Spotify 请求失败（${api.statusCode}）"
        else -> "请求未完成，请检查网络后重试"
    }
}

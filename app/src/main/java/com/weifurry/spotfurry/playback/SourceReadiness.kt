package com.weifurry.spotfurry.playback

import com.weifurry.spotfurry.data.spotify.CONTROL_PLAYBACK
import com.weifurry.spotfurry.data.spotify.READ_PLAYBACK
import com.weifurry.spotfurry.data.spotify.SpotifySession

/** Capability, account, device and actual transport state are independent. */
internal enum class Access(val label: String) {
    SIGN_IN("请先登录 Spotify"),
    AUTHORIZE("缺少遥控权限"),
    UNKNOWN("旧登录 · 遥控权限待确认"),
    GRANTED("已授予遥控权限")
}

internal fun playbackAccess(signedIn: Boolean, scopes: Set<String>?): Access = when {
    !signedIn -> Access.SIGN_IN
    scopes == null -> Access.UNKNOWN
    READ_PLAYBACK !in scopes || CONTROL_PLAYBACK !in scopes -> Access.AUTHORIZE
    else -> Access.GRANTED
}

internal fun SpotifySession.playbackAccess(): Access = playbackAccess(hasSession(), grantedScopes())

/** Ephemeral. Never serialize a device id, name or connection status into saved UI state. */
internal class RemoteDevice(val id: String, val name: String) {
    override fun toString() = "RemoteDevice"
}

internal sealed interface DeviceCheck {
    data object Checking : DeviceCheck
    data object Inactive : DeviceCheck
    data object Restricted : DeviceCheck
    data object Unconfirmed : DeviceCheck
    data class Failed(val message: String) : DeviceCheck
    class Active(val device: RemoteDevice) : DeviceCheck
}

internal enum class Readiness(val label: String, val hint: String) {
    ON_DEMAND("遥控其他设备", "Spotify Connect · 点按检查"),
    SIGN_IN("遥控需要登录", "打开账号页完成授权"),
    AUTHORIZE("遥控权限不足", "重新授权后再试，音乐库可单独使用"),
    BUSY("本机正在使用", "请先停止本机播放"),
    UNAVAILABLE("曲目不可用", "请在 Spotify 中查看"),
    CHECKING("正在检查播放设备", "检查不会开始播放"),
    NO_DEVICE("没有活跃设备", "请先在 Spotify 中选择播放设备"),
    RESTRICTED("当前设备不支持遥控", "请在 Spotify 中更换设备"),
    UNCONFIRMED("无法确定播放设备", "请确认设备后再检查"),
    FAILED("遥控设备检查失败", "检查网络后重试"),
    READY("可以发送遥控指令", "声音由所选设备输出")
}

/** null means no Connect request for this selection. Never treat it as an in-flight lookup. */
internal fun readiness(access: Access, watchActive: Boolean, available: Boolean, check: DeviceCheck?): Readiness = when {
    !available -> Readiness.UNAVAILABLE
    watchActive -> Readiness.BUSY
    check == null -> Readiness.ON_DEMAND
    access == Access.SIGN_IN -> Readiness.SIGN_IN
    access != Access.GRANTED -> Readiness.AUTHORIZE
    check is DeviceCheck.Active -> Readiness.READY
    check is DeviceCheck.Failed -> Readiness.FAILED
    check == DeviceCheck.Restricted -> Readiness.RESTRICTED
    check == DeviceCheck.Inactive -> Readiness.NO_DEVICE
    check == DeviceCheck.Unconfirmed -> Readiness.UNCONFIRMED
    else -> Readiness.CHECKING
}

/** A delayed check is allowed to cancel a tap. It must never transfer that tap to a new target. */
internal fun sameDestination(confirmed: RemoteDevice, fresh: DeviceCheck): Boolean =
    fresh is DeviceCheck.Active && confirmed.id.isNotBlank() && confirmed.id == fresh.device.id

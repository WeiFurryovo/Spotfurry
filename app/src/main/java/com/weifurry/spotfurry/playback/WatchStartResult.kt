package com.weifurry.spotfurry.playback

/** A command being queued or accepted is not a playback result. No exception text crosses into UI. */
internal sealed class WatchStartResult(val label: String) {
    data object Playing : WatchStartResult("手表正在播放")
    data object Paused : WatchStartResult("已暂停，请回播放器继续")
    data object Busy : WatchStartResult("播放器正忙，请稍后再试")
    data object Changed : WatchStartResult("选择已失效，请重新选择")
    data object Denied : WatchStartResult("本机播放指令未获允许")
    data object Rejected : WatchStartResult("播放器未接受这首歌")
    data object Disconnected : WatchStartResult("无法连接本机播放服务")
    data object ConnectionTimeout : WatchStartResult("连接播放器超时")
    data object CommandTimeout : WatchStartResult("未收到播放确认，请检查播放器")
    data object NoStatus : WatchStartResult("未能确认播放状态")
    data object Headphones : WatchStartResult("请连接耳机后重试")
    data object Timeout : WatchStartResult("准备播放超时")
    data object Stopped : WatchStartResult("本机播放已停止")
    data class Failed(val code: Int? = null) : WatchStartResult(
        if (code == null) "本机播放失败" else "本机播放失败 · $code"
    )
}

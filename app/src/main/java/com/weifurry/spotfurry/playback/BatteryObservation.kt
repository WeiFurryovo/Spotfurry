package com.weifurry.spotfurry.playback

/** Two manual, monotonic snapshots of the whole device. No background sampler or wake lock. */
internal data class BatteryReading(
    val elapsedMs: Long,
    val percent: Int?,
    val chargeMicroAh: Int?,
    val pluggedIn: Boolean?
)

internal fun describeBatteryChange(start: BatteryReading, end: BatteryReading): String {
    if (end.elapsedMs <= start.elapsedMs) return "时间不足，请重新观察"
    val seconds = (end.elapsedMs - start.elapsedMs) / 1000
    val time = "${seconds / 60} 分 ${seconds % 60} 秒"
    if (start.pluggedIn != false || end.pluggedIn != false) return "$time · 电源状态不适合比较"
    val percent = if (start.percent != null && end.percent != null) {
        "${start.percent}% → ${end.percent}%"
    } else "无电量读数"
    val charge = when {
        start.chargeMicroAh == null || end.chargeMicroAh == null -> "设备未提供电量计数"
        start.chargeMicroAh < end.chargeMicroAh -> "计数回升，差值不可用"
        start.chargeMicroAh == end.chargeMicroAh -> "电量计数未变化"
        else -> "整机减少 ${start.chargeMicroAh - end.chargeMicroAh} µAh"
    }
    return "$time · $percent\n$charge\n包含屏幕、网络与其他应用的耗电。"
}

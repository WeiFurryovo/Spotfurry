package com.weifurry.spotfurry.audio

/** Latest local trial only. Never keep device names, media URLs or account data. */
internal data class TrialReport(
    val phase: TrialPhase,
    val switches: Int = 0,
    val inactiveProgressMs: Long? = null,
    val lastOutputType: Int? = null
) {
    val output: String get() = when (lastOutputType) {
        null -> "未采到"
        2 -> "内置扬声器"
        3, 4 -> "有线耳机"
        8 -> "蓝牙 A2DP"
        11, 22 -> "USB 音频"
        23 -> "助听设备"
        26, 27, 30 -> "蓝牙 LE"
        else -> "其他输出"
    }

    val summary: String get() {
        val progress = inactiveProgressMs?.let { "${it / 1000}.${it % 1000 / 100} 秒" } ?: "未采到"
        return "最近输出 $output\n非交互时推进 $progress\n已切换 $switches 次"
    }
}

/** Main thread only. Credit position deltas within a single uninterrupted playing segment. */
internal class TrialDiagnostics(private val publish: (TrialReport) -> Unit) {
    private var report = TrialReport(TrialPhase.IDLE)
    private var previous = TrialSnapshot()
    private var lastPlayingIndex: Int? = null
    private var inactiveStart: Long? = null

    fun onSnapshot(next: TrialSnapshot, interactive: Boolean) {
        if (next.phase == TrialPhase.IDLE) return // Preserve the last result on service rebind.
        if (!previous.active) {
            report = TrialReport(next.phase)
            lastPlayingIndex = null
            inactiveStart = null
        }
        if (next.index != previous.index) {
            inactiveStart = null
            report = report.copy(lastOutputType = null)
        }
        if (next.phase == TrialPhase.PLAYING) {
            if (lastPlayingIndex != null && lastPlayingIndex != next.index) {
                report = report.copy(switches = report.switches + 1)
            }
            lastPlayingIndex = next.index
        }
        previous = next
        report = report.copy(phase = next.phase)
        sample(next.positionMs, interactive)
    }

    fun sample(positionMs: Long, interactive: Boolean) {
        val position = positionMs.coerceAtLeast(0L)
        val start = inactiveStart
        if (start != null && position >= start) {
            report = report.copy(inactiveProgressMs = (report.inactiveProgressMs ?: 0L) + (position - start))
        }
        inactiveStart = if (!interactive && previous.phase == TrialPhase.PLAYING) position else null
        if (previous.phase != TrialPhase.IDLE) publish(report)
    }

    /** Close the old interval before a seek, item replacement or release. */
    fun discontinuity(oldPositionMs: Long, newPositionMs: Long? = null) {
        if (inactiveStart == null) return
        sample(oldPositionMs, interactive = true)
        inactiveStart = newPositionMs?.coerceAtLeast(0L)
    }

    fun onRoute(type: Int) {
        if (previous.phase != TrialPhase.PLAYING || type == report.lastOutputType) return
        report = report.copy(lastOutputType = type)
        publish(report)
    }
}

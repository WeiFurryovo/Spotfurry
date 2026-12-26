package com.weifurry.spotfurry.stream

import com.weifurry.spotfurry.audio.TrialPhase

internal enum class StreamStage(val label: String) {
    LOADING("加载清单"), LICENSE("等待内容许可"), BUFFERING("缓冲中"), REBUFFERING("重新缓冲"),
    VERIFYING("确认音频输出"), ADVANCING("音频输出已推进"), PAUSED("已暂停"), ENDED("已播完"),
    STOPPED("已停止"), DISCONNECTED("检查耳机与输出"), TIMEOUT("等待超时"), FAILED("播放失败")
}

/** Fixed diagnostics only. The playback head and Media3 events do not prove audible volume. */
internal data class StreamReport(
    val format: StreamFormat,
    val protected: Boolean,
    val stage: StreamStage = StreamStage.LOADING,
    val licensed: Boolean = false,
    val advanced: Boolean = false,
    val stalls: Int = 0,
    val failure: StreamIssue? = null
) {
    val summary: String get() = buildString {
        append(format.name)
        if (protected) append(if (licensed) " · 许可已加载" else " · 未确认许可")
        append("\n").append(failure?.label ?: stage.label)
        append(if (advanced) "\n已检测到音频推进" else "\n暂未检测到音频推进")
        append(" · 重缓冲 ").append(stalls).append(" 次")
    }
}

internal class StreamMonitor(input: OnlineInput, private val publish: (StreamReport) -> Unit) {
    var report = StreamReport(input.format, input.license != null)
        private set
    private var previous = TrialPhase.IDLE
    private var closed = false
    private var baseline: Long? = null
    private var checks = 0
    private var advancing = false
    private var hasTrack = false

    init { publish(report) }

    fun track() { hasTrack = true; update(previous) }
    fun licensed() {
        if (closed || !report.protected) return
        report = report.copy(licensed = true)
        update(previous)
    }
    fun advancing() {
        if (closed || previous != TrialPhase.PLAYING) return
        advancing = true
        update(previous)
    }
    fun sampleHead(position: Long?): Boolean {
        if (closed || previous != TrialPhase.PLAYING || advancing) return false
        val start = baseline
        if (position != null) {
            if (start != null && position > start) advancing() else baseline = position
        }
        checks++
        return !advancing && checks >= 5
    }
    fun update(phase: TrialPhase, issue: StreamIssue? = null) {
        if (closed) return
        val rebuffer = previous == TrialPhase.PLAYING && phase == TrialPhase.PREPARING
        if (phase != TrialPhase.PLAYING) {
            baseline = null
            checks = 0
            advancing = false
        }
        val stage = when (phase) {
            TrialPhase.IDLE -> StreamStage.LOADING
            TrialPhase.PREPARING -> when {
                !hasTrack -> StreamStage.LOADING
                report.protected && !report.licensed -> StreamStage.LICENSE
                rebuffer || (previous == phase && report.stage == StreamStage.REBUFFERING) -> StreamStage.REBUFFERING
                else -> StreamStage.BUFFERING
            }
            TrialPhase.PLAYING -> if (advancing) StreamStage.ADVANCING else StreamStage.VERIFYING
            TrialPhase.PAUSED -> StreamStage.PAUSED
            TrialPhase.ENDED -> StreamStage.ENDED
            TrialPhase.STOPPED -> StreamStage.STOPPED
            TrialPhase.TIMEOUT -> StreamStage.TIMEOUT
            TrialPhase.HEADPHONES -> StreamStage.DISCONNECTED
            TrialPhase.FAILED -> StreamStage.FAILED
        }
        previous = phase
        closed = phase in setOf(TrialPhase.ENDED, TrialPhase.STOPPED, TrialPhase.TIMEOUT, TrialPhase.HEADPHONES, TrialPhase.FAILED)
        report = report.copy(stage = stage, advanced = report.advanced || advancing, failure = issue,
            stalls = report.stalls + if (rebuffer) 1 else 0)
        publish(report)
    }
}

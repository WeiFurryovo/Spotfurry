package com.weifurry.spotfurry.audio

/** The player is the only source of position. Never extrapolate from wall time. */
internal enum class TrialPhase(val label: String) {
    IDLE("未开始"), PREPARING("准备中"), PLAYING("播放中"), PAUSED("已暂停"),
    ENDED("已播完"), STOPPED("已停止"), HEADPHONES("请连接耳机后再试"),
    TIMEOUT("试听已超时"), FAILED("无法播放样音")
}

internal enum class TrialCommand { START, PAUSE, RESUME, OTHER, STOP }

internal data class TrialSnapshot(
    val phase: TrialPhase = TrialPhase.IDLE,
    val index: Int = 0,
    val positionMs: Long = 0L,
    val durationMs: Long = 0L
) {
    val active: Boolean get() = phase == TrialPhase.PREPARING || phase == TrialPhase.PLAYING || phase == TrialPhase.PAUSED
    val title: String get() = trackTitles[index]
    val otherIndex: Int get() = 1 - index
    val primary: TrialCommand get() = when (phase) {
        TrialPhase.PAUSED -> TrialCommand.RESUME
        TrialPhase.PLAYING -> TrialCommand.PAUSE
        TrialPhase.PREPARING -> TrialCommand.STOP
        else -> TrialCommand.START
    }

    fun allows(action: TrialCommand): Boolean = when (action) {
        TrialCommand.OTHER -> phase == TrialPhase.PLAYING || phase == TrialPhase.PAUSED
        TrialCommand.STOP -> active
        TrialCommand.PAUSE -> phase == TrialPhase.PLAYING || phase == TrialPhase.PREPARING
        else -> action == primary
    }

    companion object {
        val trackTitles = listOf("晨光", "夜航")
        fun sample(phase: TrialPhase, index: Int, position: Long, duration: Long): TrialSnapshot {
            val length = duration.coerceAtLeast(0)
            val elapsed = position.coerceAtLeast(0).let { if (length == 0L) it else minOf(it, length) }
            return TrialSnapshot(phase, index.coerceIn(trackTitles.indices), elapsed, length)
        }
    }
}

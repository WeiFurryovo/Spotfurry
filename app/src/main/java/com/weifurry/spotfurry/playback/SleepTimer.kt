package com.weifurry.spotfurry.playback

import android.os.SystemClock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

internal enum class SleepTimerPreset(val label: String, val durationMs: Long?) {
    FIVE_MIN("5 分钟", 5 * 60_000L),
    TEN_MIN("10 分钟", 10 * 60_000L),
    FIFTEEN_MIN("15 分钟", 15 * 60_000L),
    THIRTY_MIN("30 分钟", 30 * 60_000L),
    FORTY_FIVE_MIN("45 分钟", 45 * 60_000L),
    ONE_HOUR("1 小时", 60 * 60_000L),
    END_OF_TRACK("本曲结束", null)
}

internal sealed interface SleepTimerState {
    data object Off : SleepTimerState
    data class Countdown(val endElapsedMs: Long, val durationMs: Long) : SleepTimerState
    data object EndOfTrack : SleepTimerState

    val active: Boolean get() = this !is Off
}

internal class SleepTimerController(
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate),
    private val clock: () -> Long = SystemClock::elapsedRealtime
) {
    private val mutable = MutableStateFlow<SleepTimerState>(SleepTimerState.Off)
    val state: StateFlow<SleepTimerState> = mutable.asStateFlow()
    private var job: Job? = null

    fun schedule(preset: SleepTimerPreset, onExpire: () -> Unit) {
        job?.cancel()
        job = null
        val duration = preset.durationMs
        if (duration == null) {
            mutable.value = SleepTimerState.EndOfTrack
            return
        }
        val endMs = clock() + duration
        val target = SleepTimerState.Countdown(endElapsedMs = endMs, durationMs = duration)
        mutable.value = target
        job = scope.launch {
            while (true) {
                val left = endMs - clock()
                if (left <= 0L) break
                delay(minOf(left, 1_000L))
            }
            if (mutable.value == target) {
                mutable.value = SleepTimerState.Off
                job = null
                onExpire()
            }
        }
    }

    fun cancel() {
        job?.cancel()
        job = null
        mutable.value = SleepTimerState.Off
    }

    /** Consumes an active EndOfTrack sleep timer; returns true if playback should stop advancing. */
    fun consumeEndOfTrack(): Boolean {
        if (mutable.value != SleepTimerState.EndOfTrack) return false
        mutable.value = SleepTimerState.Off
        return true
    }

    fun remainingMs(nowMs: Long = clock()): Long? =
        (mutable.value as? SleepTimerState.Countdown)?.let { (it.endElapsedMs - nowMs).coerceAtLeast(0L) }
}

internal fun formatSleepRemaining(remainingMs: Long): String {
    val totalSeconds = ((remainingMs + 999L) / 1_000L).coerceAtLeast(0L)
    val hours = totalSeconds / 3_600L
    val minutes = (totalSeconds % 3_600L) / 60L
    val seconds = totalSeconds % 60L
    return if (hours > 0L) {
        "%d:%02d:%02d".format(hours, minutes, seconds)
    } else {
        "%02d:%02d".format(minutes, seconds)
    }
}

internal val watchSleepTimer = SleepTimerController()

package com.weifurry.spotfurry.audio

/**
 * Pure-Kotlin state machine coordinating [TrialSnapshot] transitions, command gating,
 * timeout invalidation, output safety and session release.
 *
 * All methods must be invoked from the service main looper (or single test thread).
 */
internal enum class ResumeOutcome {
    PLAYING,
    PREPARING,
    STAY_PAUSED
}

internal interface LocalTrialBackend {
    fun hasSafeOutput(): Boolean
    fun preparationTimeout(defaultMs: Long): Long = defaultMs
    fun prepareAndPlay(index: Int)
    fun pause()
    fun resume(): ResumeOutcome
    fun stopAndReleaseSession()
    fun currentPositionMs(): Long
    fun durationMs(): Long
}

internal interface LocalTrialTimer {
    fun schedule(delayMs: Long, token: Int)
    fun cancel()
}

internal class LocalTrialEngine(
    private val backend: LocalTrialBackend,
    private val timer: LocalTrialTimer,
    private val onSnapshotChanged: (TrialSnapshot) -> Unit = {},
    private val prepareTimeoutMs: Long = DEFAULT_PREPARE_TIMEOUT_MS,
    private val pausedIdleTimeoutMs: Long = DEFAULT_PAUSED_IDLE_TIMEOUT_MS
) {
    var snapshot: TrialSnapshot = TrialSnapshot()
        private set

    private var generation: Int = 0

    fun dispatch(command: TrialCommand): TrialSnapshot {
        if (!snapshot.allows(command)) {
            return snapshot
        }

        return when (command) {
            TrialCommand.START -> startTrack(snapshot.index)
            TrialCommand.OTHER -> startTrack(snapshot.otherIndex)
            TrialCommand.PAUSE -> pauseActive()
            TrialCommand.RESUME -> resumePaused()
            TrialCommand.STOP -> finishWith(TrialPhase.STOPPED, positionMs = 0L, durationMs = 0L)
        }
    }

    fun onPlaybackReady(isPlaying: Boolean): TrialSnapshot {
        if (!isPlaying) return snapshot
        if (snapshot.phase != TrialPhase.PREPARING && snapshot.phase != TrialPhase.PLAYING) {
            // A queued ready callback cannot reverse an explicit pause or a lost output.
            if (snapshot.phase == TrialPhase.PAUSED) backend.pause()
            return snapshot
        }
        if (!backend.hasSafeOutput()) {
            return onOutputDisconnected()
        }
        timer.cancel()
        return update(
            TrialSnapshot.sample(
                phase = TrialPhase.PLAYING,
                index = snapshot.index,
                position = backend.currentPositionMs(),
                duration = backend.durationMs()
            )
        )
    }

    /** Reuse the prepare timer once per stall. Duplicate callbacks cannot extend it. */
    fun onRebuffering(): TrialSnapshot {
        if (snapshot.phase != TrialPhase.PLAYING) return snapshot
        val token = nextGeneration()
        timer.schedule(backend.preparationTimeout(prepareTimeoutMs), token)
        return update(TrialSnapshot.sample(TrialPhase.PREPARING, snapshot.index,
            backend.currentPositionMs(), backend.durationMs()))
    }

    fun onTrackEnded(): TrialSnapshot {
        if (!snapshot.active) return snapshot
        val duration = maxOf(backend.durationMs(), snapshot.durationMs).coerceAtLeast(0L)
        return finishWith(TrialPhase.ENDED, positionMs = duration, durationMs = duration)
    }

    fun onOutputDisconnected(): TrialSnapshot {
        if (!snapshot.active) return snapshot
        return finishWith(TrialPhase.HEADPHONES, positionMs = 0L, durationMs = 0L)
    }

    fun onAudioFocusLost(): TrialSnapshot {
        if (snapshot.phase != TrialPhase.PLAYING && snapshot.phase != TrialPhase.PREPARING) {
            return snapshot
        }
        val position = if (snapshot.phase == TrialPhase.PLAYING) backend.currentPositionMs() else snapshot.positionMs
        val duration = if (snapshot.phase == TrialPhase.PLAYING) backend.durationMs() else snapshot.durationMs
        val token = nextGeneration()
        backend.pause()
        if (token != generation) return snapshot
        timer.schedule(pausedIdleTimeoutMs, token)
        return update(
            TrialSnapshot.sample(
                phase = TrialPhase.PAUSED,
                index = snapshot.index,
                position = position,
                duration = duration
            )
        )
    }

    fun onExternalPause(): TrialSnapshot {
        if (snapshot.phase == TrialPhase.PREPARING) return onAudioFocusLost()
        if (snapshot.phase != TrialPhase.PLAYING) return snapshot
        val position = backend.currentPositionMs()
        val duration = backend.durationMs()
        val token = nextGeneration()
        timer.schedule(pausedIdleTimeoutMs, token)
        return update(
            TrialSnapshot.sample(
                phase = TrialPhase.PAUSED,
                index = snapshot.index,
                position = position,
                duration = duration
            )
        )
    }

    fun onExternalStop(): TrialSnapshot {
        if (!snapshot.active) return snapshot
        return finishWith(TrialPhase.STOPPED, positionMs = 0L, durationMs = 0L)
    }

    fun onPlayerError(): TrialSnapshot {
        if (!snapshot.active) return snapshot
        return finishWith(TrialPhase.FAILED, positionMs = 0L, durationMs = 0L)
    }

    fun onTimeout(token: Int): TrialSnapshot {
        if (token != generation) return snapshot
        if (snapshot.phase != TrialPhase.PREPARING && snapshot.phase != TrialPhase.PAUSED) return snapshot
        return finishWith(TrialPhase.TIMEOUT, positionMs = 0L, durationMs = 0L)
    }

    /**
     * Reads position strictly from the player while playing.
     * While paused or inactive, never moves or extrapolates the clock.
     */
    fun syncPosition(): TrialSnapshot {
        if (snapshot.phase != TrialPhase.PLAYING) return snapshot
        if (!backend.hasSafeOutput()) {
            return onOutputDisconnected()
        }
        val sampled =
            TrialSnapshot.sample(
                phase = TrialPhase.PLAYING,
                index = snapshot.index,
                position = backend.currentPositionMs(),
                duration = backend.durationMs()
            )
        return if (sampled == snapshot) snapshot else update(sampled)
    }

    fun release() {
        nextGeneration()
        timer.cancel()
        if (snapshot.active) {
            backend.stopAndReleaseSession()
            update(TrialSnapshot.sample(TrialPhase.STOPPED, snapshot.index, 0L, 0L))
        }
    }

    private fun startTrack(targetIndex: Int): TrialSnapshot {
        val safeIndex = targetIndex.coerceIn(TrialSnapshot.trackTitles.indices)
        if (!backend.hasSafeOutput()) {
            nextGeneration()
            timer.cancel()
            backend.stopAndReleaseSession()
            return update(TrialSnapshot.sample(TrialPhase.HEADPHONES, safeIndex, 0L, 0L))
        }

        val token = nextGeneration()
        update(TrialSnapshot.sample(TrialPhase.PREPARING, safeIndex, 0L, 0L))
        if (token != generation || snapshot.phase != TrialPhase.PREPARING) return snapshot
        timer.schedule(backend.preparationTimeout(prepareTimeoutMs), token)
        try {
            backend.prepareAndPlay(safeIndex)
        } catch (_: Exception) {
            if (token == generation) onPlayerError()
        }
        return snapshot
    }

    private fun pauseActive(): TrialSnapshot {
        val position = backend.currentPositionMs()
        val duration = backend.durationMs()
        val token = nextGeneration()
        backend.pause()
        if (token != generation) return snapshot
        timer.schedule(pausedIdleTimeoutMs, token)
        return update(
            TrialSnapshot.sample(
                phase = TrialPhase.PAUSED,
                index = snapshot.index,
                position = position,
                duration = duration
            )
        )
    }

    private fun resumePaused(): TrialSnapshot {
        if (!backend.hasSafeOutput()) {
            return finishWith(TrialPhase.HEADPHONES, positionMs = 0L, durationMs = 0L)
        }
        val token = nextGeneration()
        val position = backend.currentPositionMs()
        val duration = maxOf(backend.durationMs(), snapshot.durationMs)
        val outcome = try {
            backend.resume()
        } catch (_: Exception) {
            return if (token == generation) onPlayerError() else snapshot
        }
        // A synchronous disconnect or player failure has already ended this session.
        if (token != generation || snapshot.phase != TrialPhase.PAUSED) return snapshot
        return when (outcome) {
            ResumeOutcome.PLAYING -> {
                timer.cancel()
                update(
                    TrialSnapshot.sample(
                        phase = TrialPhase.PLAYING,
                        index = snapshot.index,
                        position = position,
                        duration = duration
                    )
                )
            }
            ResumeOutcome.PREPARING -> {
                timer.schedule(backend.preparationTimeout(prepareTimeoutMs), token)
                update(
                    TrialSnapshot.sample(
                        phase = TrialPhase.PREPARING,
                        index = snapshot.index,
                        position = position,
                        duration = duration
                    )
                )
            }
            ResumeOutcome.STAY_PAUSED -> {
                timer.schedule(pausedIdleTimeoutMs, token)
                update(
                    TrialSnapshot.sample(
                        phase = TrialPhase.PAUSED,
                        index = snapshot.index,
                        position = position,
                        duration = duration
                    )
                )
            }
        }
    }

    private fun finishWith(
        phase: TrialPhase,
        positionMs: Long,
        durationMs: Long
    ): TrialSnapshot {
        nextGeneration()
        timer.cancel()
        backend.stopAndReleaseSession()
        return update(TrialSnapshot.sample(phase, snapshot.index, positionMs, durationMs))
    }

    private fun nextGeneration(): Int {
        generation += 1
        return generation
    }

    private fun update(next: TrialSnapshot): TrialSnapshot {
        snapshot = next
        onSnapshotChanged(next)
        return next
    }

    companion object {
        const val DEFAULT_PREPARE_TIMEOUT_MS = 10_000L
        const val DEFAULT_PAUSED_IDLE_TIMEOUT_MS = 180_000L
    }
}

/**
 * External media output device types that avoid playing out of the built-in watch speaker.
 * Matches [android.media.AudioDeviceInfo] constants so this check remains pure JVM testable.
 * Deliberately excludes TYPE_BLUETOOTH_SCO (7), which does not route USAGE_MEDIA audio.
 */
internal fun isSafeExternalMediaOutputType(deviceType: Int): Boolean =
    when (deviceType) {
        DEVICE_TYPE_WIRED_HEADSET,
        DEVICE_TYPE_WIRED_HEADPHONES,
        DEVICE_TYPE_BLUETOOTH_A2DP,
        DEVICE_TYPE_USB_DEVICE,
        DEVICE_TYPE_AUX_LINE,
        DEVICE_TYPE_USB_HEADSET,
        DEVICE_TYPE_HEARING_AID,
        DEVICE_TYPE_BLE_HEADSET,
        DEVICE_TYPE_BLE_SPEAKER,
        DEVICE_TYPE_BLE_BROADCAST -> true
        else -> false
    }

internal fun formatTrialProgress(snapshot: TrialSnapshot): String {
    val positionText = formatMillisClock(snapshot.positionMs)
    val durationText =
        if (snapshot.durationMs > 0L) {
            formatMillisClock(snapshot.durationMs)
        } else {
            "--:--"
        }
    return "$positionText / $durationText"
}

internal fun formatMillisClock(millis: Long): String {
    val totalSeconds = (millis.coerceAtLeast(0L) / 1000L).toInt()
    val minutes = totalSeconds / 60
    val seconds = totalSeconds % 60
    return "%d:%02d".format(minutes, seconds)
}

private const val DEVICE_TYPE_WIRED_HEADSET = 3
private const val DEVICE_TYPE_WIRED_HEADPHONES = 4
private const val DEVICE_TYPE_BLUETOOTH_A2DP = 8
private const val DEVICE_TYPE_USB_DEVICE = 11
private const val DEVICE_TYPE_AUX_LINE = 19
private const val DEVICE_TYPE_USB_HEADSET = 22
private const val DEVICE_TYPE_HEARING_AID = 23
private const val DEVICE_TYPE_BLE_HEADSET = 26
private const val DEVICE_TYPE_BLE_SPEAKER = 27
private const val DEVICE_TYPE_BLE_BROADCAST = 30

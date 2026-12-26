package com.weifurry.spotfurry.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalTrialTest {
    private class FakeBackend : LocalTrialBackend {
        var safeOutput: Boolean = true
        var positionMs: Long = 0L
        var durationMs: Long = 24_000L
        var resumeOutcome: ResumeOutcome = ResumeOutcome.PLAYING

        var duringPrepare: () -> Unit = {}
        var duringResume: () -> Unit = {}
        val preparedIndices = mutableListOf<Int>()
        var pauseCount = 0
        var resumeCount = 0
        var releaseCount = 0

        override fun hasSafeOutput(): Boolean = safeOutput

        override fun prepareAndPlay(index: Int) {
            preparedIndices += index
            duringPrepare()
        }

        override fun pause() {
            pauseCount += 1
        }

        override fun resume(): ResumeOutcome {
            resumeCount += 1
            duringResume()
            return resumeOutcome
        }

        override fun stopAndReleaseSession() {
            releaseCount += 1
        }

        override fun currentPositionMs(): Long = positionMs

        override fun durationMs(): Long = durationMs
    }

    private class FakeTimer : LocalTrialTimer {
        var scheduledDelayMs: Long? = null
        var scheduledToken: Int? = null
        var cancelCount = 0

        override fun schedule(delayMs: Long, token: Int) {
            scheduledDelayMs = delayMs
            scheduledToken = token
        }

        override fun cancel() {
            cancelCount += 1
            scheduledDelayMs = null
            scheduledToken = null
        }
    }

    @Test fun repeatedBufferCallbacksCannotPostponeTimeoutOrRevivePausedOutput() {
        val backend = FakeBackend()
        val timer = FakeTimer()
        val engine = LocalTrialEngine(backend, timer)
        engine.dispatch(TrialCommand.START)
        engine.onPlaybackReady(true)
        backend.positionMs = 3_200L
        engine.onRebuffering()
        assertEquals(TrialPhase.PREPARING, engine.snapshot.phase)
        val token = requireNotNull(timer.scheduledToken)
        engine.onRebuffering()
        assertEquals(token, timer.scheduledToken)
        engine.onAudioFocusLost()
        assertEquals(3_200L, engine.snapshot.positionMs)
        engine.onTimeout(token)
        engine.onPlaybackReady(true)
        assertEquals(TrialPhase.PAUSED, engine.snapshot.phase)
        engine.dispatch(TrialCommand.RESUME)
        engine.onRebuffering()
        engine.onTimeout(requireNotNull(timer.scheduledToken))
        assertEquals(TrialPhase.TIMEOUT, engine.snapshot.phase)
        assertEquals(1, backend.releaseCount)
    }

    @Test fun rebufferRecoveryCancelsTimeoutAndDisconnectEndsOwnership() {
        val backend = FakeBackend()
        val timer = FakeTimer()
        val engine = LocalTrialEngine(backend, timer)
        engine.dispatch(TrialCommand.START)
        engine.onPlaybackReady(true)
        engine.onRebuffering()
        val token = requireNotNull(timer.scheduledToken)
        engine.onPlaybackReady(true)
        assertNull(timer.scheduledToken)
        engine.onTimeout(token)
        assertEquals(TrialPhase.PLAYING, engine.snapshot.phase)
        engine.onRebuffering()
        engine.onOutputDisconnected()
        engine.onPlaybackReady(true)
        assertEquals(TrialPhase.HEADPHONES, engine.snapshot.phase)
    }

    @Test
    fun sampleClampsProgressAndIndexBounds() {
        val negative = TrialSnapshot.sample(TrialPhase.PLAYING, -5, -100L, -50L)
        assertEquals(0, negative.index)
        assertEquals("晨光", negative.title)
        assertEquals(0L, negative.positionMs)
        assertEquals(0L, negative.durationMs)

        val overflow = TrialSnapshot.sample(TrialPhase.PLAYING, 99, 30_000L, 24_000L)
        assertEquals(1, overflow.index)
        assertEquals("夜航", overflow.title)
        assertEquals(24_000L, overflow.positionMs)
        assertEquals(24_000L, overflow.durationMs)

        val unknownDuration = TrialSnapshot.sample(TrialPhase.PLAYING, 0, 5_000L, 0L)
        assertEquals(5_000L, unknownDuration.positionMs)
        assertEquals(0L, unknownDuration.durationMs)
        assertEquals("0:05 / --:--", formatTrialProgress(unknownDuration))
        assertEquals("0:24 / 0:24", formatTrialProgress(overflow))
    }

    @Test
    fun snapshotCommandGatingMatchesEachPhase() {
        val idle = TrialSnapshot(TrialPhase.IDLE)
        assertFalse(idle.active)
        assertEquals(TrialCommand.START, idle.primary)
        assertTrue(idle.allows(TrialCommand.START))
        assertFalse(idle.allows(TrialCommand.PAUSE))
        assertFalse(idle.allows(TrialCommand.RESUME))
        assertFalse(idle.allows(TrialCommand.OTHER))
        assertFalse(idle.allows(TrialCommand.STOP))

        val preparing = TrialSnapshot(TrialPhase.PREPARING)
        assertTrue(preparing.active)
        assertEquals(TrialCommand.STOP, preparing.primary)
        assertTrue(preparing.allows(TrialCommand.STOP))
        assertFalse(preparing.allows(TrialCommand.START))
        assertFalse(preparing.allows(TrialCommand.OTHER))

        val playing = TrialSnapshot(TrialPhase.PLAYING, index = 0)
        assertTrue(playing.active)
        assertEquals(TrialCommand.PAUSE, playing.primary)
        assertTrue(playing.allows(TrialCommand.PAUSE))
        assertTrue(playing.allows(TrialCommand.OTHER))
        assertTrue(playing.allows(TrialCommand.STOP))
        assertFalse(playing.allows(TrialCommand.START))
        assertFalse(playing.allows(TrialCommand.RESUME))

        val paused = TrialSnapshot(TrialPhase.PAUSED, index = 1)
        assertTrue(paused.active)
        assertEquals(TrialCommand.RESUME, paused.primary)
        assertEquals(0, paused.otherIndex)
        assertTrue(paused.allows(TrialCommand.RESUME))
        assertTrue(paused.allows(TrialCommand.OTHER))
        assertTrue(paused.allows(TrialCommand.STOP))
        assertFalse(paused.allows(TrialCommand.PAUSE))

        listOf(
            TrialPhase.ENDED,
            TrialPhase.STOPPED,
            TrialPhase.HEADPHONES,
            TrialPhase.TIMEOUT,
            TrialPhase.FAILED
        ).forEach { terminal ->
            val snap = TrialSnapshot(terminal)
            assertFalse(snap.active)
            assertEquals(TrialCommand.START, snap.primary)
            assertTrue(snap.allows(TrialCommand.START))
            assertFalse(snap.allows(TrialCommand.OTHER))
            assertFalse(snap.allows(TrialCommand.STOP))
        }
    }

    @Test
    fun duplicateClicksDoNotRetriggerPreparePauseResumeOrSwitch() {
        val backend = FakeBackend()
        val timer = FakeTimer()
        val engine = LocalTrialEngine(backend, timer)

        engine.dispatch(TrialCommand.START)
        engine.dispatch(TrialCommand.START)
        assertEquals(TrialPhase.PREPARING, engine.snapshot.phase)
        assertEquals(listOf(0), backend.preparedIndices)

        backend.positionMs = 3_000L
        engine.onPlaybackReady(isPlaying = true)
        assertEquals(TrialPhase.PLAYING, engine.snapshot.phase)

        engine.dispatch(TrialCommand.PAUSE)
        engine.dispatch(TrialCommand.PAUSE)
        assertEquals(TrialPhase.PAUSED, engine.snapshot.phase)
        assertEquals(1, backend.pauseCount)

        engine.dispatch(TrialCommand.RESUME)
        engine.dispatch(TrialCommand.RESUME)
        assertEquals(TrialPhase.PLAYING, engine.snapshot.phase)
        assertEquals(1, backend.resumeCount)

        engine.dispatch(TrialCommand.OTHER)
        engine.dispatch(TrialCommand.OTHER)
        assertEquals(TrialPhase.PREPARING, engine.snapshot.phase)
        assertEquals(1, engine.snapshot.index)
        assertEquals(listOf(0, 1), backend.preparedIndices)
    }

    @Test
    fun stopWhilePreparingCancelsTimerReleasesAndIgnoresLateReadyAndTimeout() {
        val backend = FakeBackend()
        val timer = FakeTimer()
        val engine = LocalTrialEngine(backend, timer)

        engine.dispatch(TrialCommand.START)
        val prepareToken = requireNotNull(timer.scheduledToken)
        assertEquals(TrialPhase.PREPARING, engine.snapshot.phase)

        engine.dispatch(TrialCommand.STOP)
        assertEquals(TrialPhase.STOPPED, engine.snapshot.phase)
        assertEquals(0L, engine.snapshot.positionMs)
        assertEquals(1, backend.releaseCount)
        assertEquals(null, timer.scheduledToken)

        // Late ready event or stale timeout from the canceled prepare must be ignored.
        engine.onPlaybackReady(isPlaying = true)
        engine.onTimeout(prepareToken)
        assertEquals(TrialPhase.STOPPED, engine.snapshot.phase)
        assertEquals(1, backend.releaseCount)

        // Repeated STOP while already stopped is a no-op.
        engine.dispatch(TrialCommand.STOP)
        assertEquals(1, backend.releaseCount)
    }

    @Test
    fun naturalCompletionReleasesSessionAndRecordsEndDuration() {
        val backend = FakeBackend().apply { durationMs = 24_000L }
        val timer = FakeTimer()
        val engine = LocalTrialEngine(backend, timer)

        engine.dispatch(TrialCommand.START)
        backend.positionMs = 1_500L
        engine.onPlaybackReady(isPlaying = true)
        assertEquals(1_500L, engine.snapshot.positionMs)

        backend.positionMs = 12_000L
        engine.syncPosition()
        assertEquals(12_000L, engine.snapshot.positionMs)

        engine.dispatch(TrialCommand.PAUSE)
        // Paused position must stay frozen even if backend value drifts or sync is called.
        backend.positionMs = 19_000L
        engine.syncPosition()
        assertEquals(12_000L, engine.snapshot.positionMs)

        backend.positionMs = 12_000L
        engine.dispatch(TrialCommand.RESUME)
        engine.onTrackEnded()

        assertEquals(TrialPhase.ENDED, engine.snapshot.phase)
        assertFalse(engine.snapshot.active)
        assertEquals(24_000L, engine.snapshot.positionMs)
        assertEquals(24_000L, engine.snapshot.durationMs)
        assertEquals(1, backend.releaseCount)
        assertEquals(null, timer.scheduledToken)
        assertTrue(engine.snapshot.allows(TrialCommand.START))
    }

    @Test
    fun headphonesRequiredAndDisconnectPreventsSpeakerPlayback() {
        val backend = FakeBackend().apply { safeOutput = false }
        val timer = FakeTimer()
        val engine = LocalTrialEngine(backend, timer)

        // Start blocked when no headphone output is connected.
        engine.dispatch(TrialCommand.START)
        assertEquals(TrialPhase.HEADPHONES, engine.snapshot.phase)
        assertTrue(backend.preparedIndices.isEmpty())
        assertEquals(1, backend.releaseCount)

        // Connect headphones and start playing.
        backend.safeOutput = true
        engine.dispatch(TrialCommand.START)
        engine.onPlaybackReady(isPlaying = true)
        assertEquals(TrialPhase.PLAYING, engine.snapshot.phase)

        // Disconnect headphones mid-playback -> stop & release immediately.
        backend.safeOutput = false
        engine.onOutputDisconnected()
        assertEquals(TrialPhase.HEADPHONES, engine.snapshot.phase)
        assertEquals(2, backend.releaseCount)

        // Connect again, pause, then unplug headphones before resume -> refuse resume.
        backend.safeOutput = true
        engine.dispatch(TrialCommand.START)
        engine.onPlaybackReady(isPlaying = true)
        engine.dispatch(TrialCommand.PAUSE)
        backend.safeOutput = false
        engine.dispatch(TrialCommand.RESUME)
        assertEquals(TrialPhase.HEADPHONES, engine.snapshot.phase)
        assertEquals(0, backend.resumeCount)
        assertEquals(3, backend.releaseCount)
    }

    @Test
    fun audioFocusLossPausesWithoutAutoResumingAndTimeoutReleases() {
        val backend = FakeBackend()
        val timer = FakeTimer()
        val engine = LocalTrialEngine(backend, timer)

        engine.dispatch(TrialCommand.START)
        backend.positionMs = 6_000L
        engine.onPlaybackReady(isPlaying = true)

        engine.onAudioFocusLost()
        assertEquals(TrialPhase.PAUSED, engine.snapshot.phase)
        assertEquals(6_000L, engine.snapshot.positionMs)
        assertEquals(1, backend.pauseCount)
        val idleToken = requireNotNull(timer.scheduledToken)

        // Stray ready callback while PAUSED must never auto-resume playback.
        engine.onPlaybackReady(isPlaying = true)
        assertEquals(TrialPhase.PAUSED, engine.snapshot.phase)

        // If focus is still denied on manual resume, stay paused.
        backend.resumeOutcome = ResumeOutcome.STAY_PAUSED
        engine.dispatch(TrialCommand.RESUME)
        assertEquals(TrialPhase.PAUSED, engine.snapshot.phase)
        val nextIdleToken = requireNotNull(timer.scheduledToken)

        // Stale timer token must be ignored; active timer token stops & releases.
        engine.onTimeout(idleToken)
        assertEquals(TrialPhase.PAUSED, engine.snapshot.phase)
        engine.onTimeout(nextIdleToken)
        assertEquals(TrialPhase.TIMEOUT, engine.snapshot.phase)
        assertEquals(1, backend.releaseCount)
    }

    @Test
    fun playerErrorAndServiceReleaseCleanUpActiveState() {
        val backend = FakeBackend()
        val timer = FakeTimer()
        val engine = LocalTrialEngine(backend, timer)

        engine.dispatch(TrialCommand.START)
        engine.onPlayerError()
        assertEquals(TrialPhase.FAILED, engine.snapshot.phase)
        assertEquals(1, backend.releaseCount)

        // Releasing while already inactive does not double-release.
        engine.release()
        assertEquals(1, backend.releaseCount)

        // Releasing while active stops and cleans up.
        engine.dispatch(TrialCommand.START)
        engine.onPlaybackReady(isPlaying = true)
        engine.release()
        assertEquals(TrialPhase.STOPPED, engine.snapshot.phase)
        assertEquals(2, backend.releaseCount)
    }

    @Test
    fun externalMediaOutputFilterRejectsSpeakerEarpieceAndSco() {
        assertFalse(isSafeExternalMediaOutputType(1)) // BUILTIN_EARPIECE
        assertFalse(isSafeExternalMediaOutputType(2)) // BUILTIN_SPEAKER
        assertFalse(isSafeExternalMediaOutputType(7)) // BLUETOOTH_SCO (voice, not media)

        assertTrue(isSafeExternalMediaOutputType(3)) // WIRED_HEADSET
        assertTrue(isSafeExternalMediaOutputType(4)) // WIRED_HEADPHONES
        assertTrue(isSafeExternalMediaOutputType(8)) // BLUETOOTH_A2DP
        assertTrue(isSafeExternalMediaOutputType(22)) // USB_HEADSET
        assertTrue(isSafeExternalMediaOutputType(23)) // HEARING_AID
        assertTrue(isSafeExternalMediaOutputType(26)) // BLE_HEADSET
        assertTrue(isSafeExternalMediaOutputType(27)) // BLE_SPEAKER
    }

    @Test
    fun playableMediaOutputPolicyAllowsSpeakerByDefaultAndHonorsHeadphonesOnly() {
        // Default mode (requireHeadphonesOnly = false): speaker & external headphones allowed; earpiece & SCO rejected.
        assertTrue(isPlayableMediaOutputType(2, requireHeadphonesOnly = false)) // BUILTIN_SPEAKER
        assertTrue(isPlayableMediaOutputType(8, requireHeadphonesOnly = false)) // BLUETOOTH_A2DP
        assertTrue(isPlayableMediaOutputType(26, requireHeadphonesOnly = false)) // BLE_HEADSET
        assertFalse(isPlayableMediaOutputType(1, requireHeadphonesOnly = false)) // BUILTIN_EARPIECE
        assertFalse(isPlayableMediaOutputType(7, requireHeadphonesOnly = false)) // BLUETOOTH_SCO

        // Strict headphones-only mode (requireHeadphonesOnly = true): speaker rejected; external headphones allowed.
        assertFalse(isPlayableMediaOutputType(2, requireHeadphonesOnly = true)) // BUILTIN_SPEAKER
        assertTrue(isPlayableMediaOutputType(8, requireHeadphonesOnly = true)) // BLUETOOTH_A2DP
        assertTrue(isPlayableMediaOutputType(26, requireHeadphonesOnly = true)) // BLE_HEADSET
        assertFalse(isPlayableMediaOutputType(1, requireHeadphonesOnly = true)) // BUILTIN_EARPIECE
        assertFalse(isPlayableMediaOutputType(7, requireHeadphonesOnly = true)) // BLUETOOTH_SCO
    }

    @Test
    fun synchronousCallbacksCannotOverwriteTerminalStateOrReturnStaleCommands() {
        val backend = FakeBackend()
        val timer = FakeTimer()
        val engine = LocalTrialEngine(backend, timer)
        backend.duringPrepare = { engine.onPlaybackReady(true) }
        assertEquals(TrialPhase.PLAYING, engine.dispatch(TrialCommand.START).phase)
        engine.dispatch(TrialCommand.PAUSE)
        backend.duringResume = { engine.onOutputDisconnected() }
        assertEquals(TrialPhase.HEADPHONES, engine.dispatch(TrialCommand.RESUME).phase)
        assertEquals(1, backend.releaseCount)
        assertEquals(null, timer.scheduledToken)
    }

    @Test
    fun repeatedSwitchesIgnoreLatePrepareTimersEvenAfterReady() {
        val backend = FakeBackend()
        val timer = FakeTimer()
        val engine = LocalTrialEngine(backend, timer)
        engine.dispatch(TrialCommand.START)
        engine.onPlaybackReady(true)
        repeat(50) { i ->
            engine.dispatch(TrialCommand.OTHER)
            val token = requireNotNull(timer.scheduledToken)
            engine.dispatch(TrialCommand.OTHER)
            engine.onPlaybackReady(true)
            engine.onTimeout(token)
            assertEquals(TrialPhase.PLAYING, engine.snapshot.phase)
            assertEquals((i + 1) % 2, engine.snapshot.index)
        }
        engine.onOutputDisconnected()
        engine.onOutputDisconnected()
        assertEquals(51, backend.preparedIndices.size)
        assertEquals(1, backend.releaseCount)
    }

    @Test fun pendingLoadCannotResumeAfterSystemPause() {
        val backend = FakeBackend()
        val timer = FakeTimer()
        val engine = LocalTrialEngine(backend, timer)
        engine.dispatch(TrialCommand.START)
        val token = requireNotNull(timer.scheduledToken)
        engine.onExternalPause()
        assertEquals(TrialPhase.PAUSED, engine.snapshot.phase)
        val pausedCalls = backend.pauseCount
        engine.onPlaybackReady(true)
        engine.onTimeout(token)
        assertEquals(TrialPhase.PAUSED, engine.snapshot.phase)
        assertEquals(pausedCalls + 1, backend.pauseCount)
        assertEquals(0, backend.resumeCount)
    }

    @Test fun disconnectDuringLoadStaysStoppedEvenAfterOutputReturns() {
        val backend = FakeBackend()
        val timer = FakeTimer()
        val engine = LocalTrialEngine(backend, timer)
        engine.dispatch(TrialCommand.START)
        val token = requireNotNull(timer.scheduledToken)
        backend.safeOutput = false
        engine.onOutputDisconnected()
        backend.safeOutput = true
        engine.onPlaybackReady(true)
        engine.dispatch(TrialCommand.RESUME)
        engine.onTimeout(token)
        assertEquals(TrialPhase.HEADPHONES, engine.snapshot.phase)
        assertEquals(1, backend.releaseCount)
        assertEquals(0, backend.resumeCount)
    }

    @Test fun onlyUserDocumentReferencesAreAccepted() {
        for (location in listOf(null, "https://example.org/test", "file:///sdcard/test", "content:///clip", "content://provider", "spotify:track:sample", "content://example/" + "x".repeat(8200))) {
            assertNull(LocalDocument.selected(location, "title"))
        }
        val item = requireNotNull(LocalDocument.selected("content://provider/document/42", " test\nfile "))
        assertEquals("testfile", item.title)
        assertFalse(item.toString().contains("provider"))
        assertEquals("本地音频", LocalDocument.selected(item.location, null)?.title)
    }
}

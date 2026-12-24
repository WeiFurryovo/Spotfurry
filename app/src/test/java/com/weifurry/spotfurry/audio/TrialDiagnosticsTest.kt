package com.weifurry.spotfurry.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TrialDiagnosticsTest {
    private lateinit var result: TrialReport
    private val recorder = TrialDiagnostics { result = it }

    private fun event(phase: TrialPhase, ms: Long = 0, index: Int = 0, interactive: Boolean = true) {
        recorder.onSnapshot(TrialSnapshot(phase, index, ms, 24_000L), interactive)
    }

    @Test fun onlyCountsObservedPositionWhilePlayingAndNonInteractive() {
        event(TrialPhase.PLAYING, 500)
        recorder.sample(1_000, interactive = false)
        recorder.sample(1_500, interactive = false)
        event(TrialPhase.PAUSED, 2_200, interactive = false)
        recorder.sample(9_500, interactive = false)
        event(TrialPhase.PLAYING, 2_200, interactive = false)
        recorder.sample(4_000, interactive = true)
        event(TrialPhase.PAUSED, 8_500)
        assertEquals(3_000L, result.inactiveProgressMs)
    }

    @Test fun ignoresSeekJumpAndDoesNotCreditSyntheticEndPosition() {
        event(TrialPhase.PLAYING, 1_000, interactive = false)
        recorder.discontinuity(1_800, 20_000)
        recorder.discontinuity(21_000)
        event(TrialPhase.ENDED, 24_000, interactive = false)
        assertEquals(1_800L, result.inactiveProgressMs)
    }

    @Test fun successfulSwitchesRequireAnActualPlayingTransition() {
        event(TrialPhase.PLAYING)
        repeat(20) { i ->
            val index = (i + 1) % 2
            event(TrialPhase.PREPARING, index = index)
            assertEquals(i, result.switches)
            repeat(2) { event(TrialPhase.PLAYING, index = index) }
            event(TrialPhase.PAUSED, index = index)
            event(TrialPhase.PLAYING, index = index)
        }
        event(TrialPhase.PREPARING, index = 1)
        event(TrialPhase.HEADPHONES, index = 1)
        assertEquals(20, result.switches)
        assertNull(result.inactiveProgressMs)
    }

    @Test fun keepsTerminalReportOnRebindButClearsItForANewTrial() {
        event(TrialPhase.PLAYING, interactive = false)
        recorder.onRoute(8)
        recorder.discontinuity(3_600)
        event(TrialPhase.HEADPHONES)
        recorder.onRoute(2)
        event(TrialPhase.IDLE)
        assertEquals("蓝牙 A2DP", result.output)
        assertEquals(TrialPhase.HEADPHONES, result.phase)
        assertEquals(3_600L, result.inactiveProgressMs)
        event(TrialPhase.PREPARING)
        assertEquals(TrialReport(TrialPhase.PREPARING), result)
    }

    @Test fun aNewTrackCannotInheritAnOldRouteOrProgressBaseline() {
        event(TrialPhase.PLAYING, 1_000, interactive = false)
        recorder.onRoute(8)
        event(TrialPhase.PREPARING, index = 1, interactive = false)
        event(TrialPhase.PLAYING, 3_000, index = 1, interactive = false)
        assertNull(result.lastOutputType)
        recorder.onRoute(2)
        recorder.sample(4_000, interactive = true)
        assertEquals("内置扬声器", result.output)
        assertEquals(1_000L, result.inactiveProgressMs)
    }
}

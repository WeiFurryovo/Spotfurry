package com.weifurry.spotfurry.widevine

import androidx.media3.common.PlaybackException
import com.weifurry.spotfurry.audio.*
import com.weifurry.spotfurry.diagnostics.WidevineSessionStatus
import com.weifurry.spotfurry.playback.*
import org.junit.Assert.*
import org.junit.Test

class WidevinePlaybackTest {
    private val file = LocalDocument.selected("content://test/doc/one", "test name")!!
    private val endpoint = "https://license.example.invalid/wv/v1"

    @Test fun systemProbeAndSpotifyEntitlementAreIndependent() {
        val router = SpotifyTrackRouter({ 1L }, { Access.GRANTED }, PlaybackCoordinator())
        val song = com.weifurry.spotfurry.data.spotify.SpotifyLibrarySong("A".repeat(22), "Test", "", true)
        val selected = SpotifySelection(song, 1L)
        for (status in WidevineSessionStatus.entries) {
            assertFalse(canOpenProtectedFile(status, true))
            assertEquals(status == WidevineSessionStatus.READY, canOpenProtectedFile(status, false))
            assertEquals(SpotifyWatchAccess.NO_PROVIDER, router.watchAccess(selected))
        }
        assertFalse(canOpenProtectedFile(null, false))
    }

    @Test fun songCheckExpiresOnAccountOrSelectionChangeAndEvenShortLocalSessions() {
        val ticket = SpotifyTrackCheck("first", 3, 9)
        assertTrue(ticket.current("first", 3, 9))
        assertFalse(ticket.current("second", 3, 9))
        assertFalse(ticket.current(null, 3, 9))
        assertFalse(ticket.current("first", 4, 9))
        assertFalse(ticket.current("first", 3, null))
        assertFalse(ticket.current("first", 3, 10))
        assertFalse(SpotifyTrackCheck("first", 3, null).current("first", 3, null))
    }

    @Test fun fileAndLicenseAddressAreBothRequiredAndRedacted() {
        assertNull(WidevineInput.selected(null, endpoint))
        assertNull(WidevineInput.selected(file, null))
        val input = WidevineInput.selected(file, endpoint)!!
        assertSame(file, input.file)
        assertEquals(endpoint, input.server.toString())
        assertFalse(input.toString().contains(input.server.host))
        assertFalse(input.toString().contains(file.title))
        assertFalse(input.toString().contains(file.location))
    }

    @Test fun rejectsEmbeddedCredentialsQueryAndUnsupportedDestinations() {
        for (address in listOf("", "http://host.example/", "https://name@license.example/", "$endpoint?x=1",
            "$endpoint#fragment", "https://host.example:444/path", "https://127.0.0.1/", "https://[::1]/",
            "https://localhost/", "https://a.local/", "$endpoint/../other", "https://open.spotify.com/track/a",
            "https://Spotify.com/", "content://test/path", "https://a.example/%00", "https://a.example/" + "a".repeat(512)
        )) assertNull(address, WidevineInput.selected(file, address))
    }

    @Test fun eitherCallbackMayArriveFirstButNeitherIsSufficientAlone() {
        for (licenseFirst in listOf(true, false)) {
            val gate = WidevineStartGate()
            assertFalse(gate.takeStart(TrialPhase.PREPARING, true))
            if (licenseFirst) gate.onLicense() else gate.onProtectedAudio()
            assertFalse(gate.takeStart(TrialPhase.PREPARING, true))
            if (licenseFirst) gate.onProtectedAudio() else gate.onLicense()
            assertFalse(gate.takeStart(TrialPhase.PREPARING, false))
            assertTrue(gate.takeStart(TrialPhase.PREPARING, true))
            gate.onLicense()
            gate.onProtectedAudio()
            assertFalse(gate.takeStart(TrialPhase.PREPARING, true))
        }
    }

    @Test fun noLateStartFromPausedOrTerminalPhases() {
        for (phase in TrialPhase.entries.filter { it != TrialPhase.PREPARING }) {
            val gate = WidevineStartGate()
            gate.onProtectedAudio()
            gate.onLicense()
            assertFalse(gate.takeStart(phase, true))
        }
    }

    @Test fun licenseArrivingAfterPauseRequiresAnExplicitResume() {
        val session = Session()
        val engine = session.engine
        engine.dispatch(TrialCommand.START)
        session.gate.onProtectedAudio()
        val oldTimeout = session.timeout
        engine.dispatch(TrialCommand.PAUSE)
        session.gate.onLicense()
        assertFalse(session.startWhenReady())
        engine.onPlaybackReady(true)
        engine.onTimeout(oldTimeout)
        assertEquals(TrialPhase.PAUSED, engine.snapshot.phase)
        assertEquals(0, session.starts)
        engine.dispatch(TrialCommand.RESUME)
        assertEquals(1, session.starts)
        assertFalse(session.startWhenReady())
        engine.onPlaybackReady(true)
        assertEquals(TrialPhase.PLAYING, engine.snapshot.phase)
    }

    @Test fun resumeBeforeLicenseWaitsForBothEventsAndPlayerConfirmation() {
        val session = Session()
        session.engine.dispatch(TrialCommand.START)
        session.engine.onAudioFocusLost()
        session.engine.dispatch(TrialCommand.RESUME)
        assertEquals(TrialPhase.PREPARING, session.engine.snapshot.phase)
        assertEquals(0, session.starts)
        session.gate.onLicense()
        assertFalse(session.startWhenReady())
        session.gate.onProtectedAudio()
        assertTrue(session.startWhenReady())
        assertEquals(TrialPhase.PREPARING, session.engine.snapshot.phase)
        session.engine.onPlaybackReady(true)
        assertEquals(TrialPhase.PLAYING, session.engine.snapshot.phase)
    }

    @Test fun disconnectStopTimeoutAndFailureAllInvalidateOldCallbacks() {
        for (reason in listOf(TrialPhase.HEADPHONES, TrialPhase.STOPPED, TrialPhase.TIMEOUT, TrialPhase.FAILED)) {
            val session = Session()
            val engine = session.engine
            engine.dispatch(TrialCommand.START)
            assertEquals(30_000L, session.timeoutMs)
            val old = session.gate
            old.onProtectedAudio()
            when (reason) {
                TrialPhase.HEADPHONES -> engine.onOutputDisconnected()
                TrialPhase.STOPPED -> engine.dispatch(TrialCommand.STOP)
                TrialPhase.TIMEOUT -> engine.onTimeout(session.timeout)
                else -> engine.onPlayerError()
            }
            assertEquals(reason, engine.snapshot.phase)
            old.onLicense()
            assertFalse(session.startWhenReady())
            engine.onPlaybackReady(true)
            assertEquals(reason, engine.snapshot.phase)
            assertEquals(1, session.releases)
            session.gate = WidevineStartGate()
            engine.dispatch(TrialCommand.START)
            old.onLicense()
            assertFalse(old.takeStart(engine.snapshot.phase, true))
            assertFalse(session.startWhenReady())
            assertEquals(0, session.starts)
        }
    }

    @Test fun prepareAndResumeExceptionsReleaseAndNeverPlayASample() {
        val session = Session()
        session.failPrepare = true
        session.engine.dispatch(TrialCommand.START)
        assertEquals(TrialPhase.FAILED, session.engine.snapshot.phase)
        session.failPrepare = false
        session.gate = WidevineStartGate()
        session.engine.dispatch(TrialCommand.START)
        session.engine.dispatch(TrialCommand.PAUSE)
        session.failResume = true
        session.engine.dispatch(TrialCommand.RESUME)
        assertEquals(TrialPhase.FAILED, session.engine.snapshot.phase)
        assertEquals(0, session.starts)
        assertEquals(2, session.releases)
    }

    @Test fun activeWidevineSessionBlocksRemoteAndCanPauseWhileWaiting() {
        val hub = PlaybackCoordinator()
        val first = hub.remoteEpoch
        var pauses = 0
        val source = hub.Publisher(WatchSource.WIDEVINE, {}, { pauses++ })
        source.update(WatchTrack(WatchPhase.WAITING, "file", "", 0, 0))
        val id = hub.active.value!!.id
        assertNull(hub.remoteEpoch)
        hub.pause(id)
        assertEquals(1, pauses)
        source.close()
        val other = hub.Publisher(WatchSource.SAMPLE, {}, { fail("wrong playback") })
        other.update(WatchTrack(WatchPhase.PLAYING, "sample", "", 0, 0))
        hub.pause(id)
        assertEquals(WatchSource.SAMPLE, hub.active.value!!.source)
        other.close()
        assertNotEquals(first, hub.remoteEpoch)
    }

    @Test fun mapsOnlyPublicErrorCodesToFixedMessages() {
        assertEquals(WidevineStep.EXPIRED, widevineFailure(PlaybackException.ERROR_CODE_DRM_LICENSE_EXPIRED))
        assertEquals(WidevineStep.DENIED, widevineFailure(PlaybackException.ERROR_CODE_DRM_LICENSE_ACQUISITION_FAILED))
        assertEquals(WidevineStep.DEVICE, widevineFailure(PlaybackException.ERROR_CODE_DRM_DEVICE_REVOKED))
        assertEquals(WidevineStep.PROVISIONING, widevineFailure(PlaybackException.ERROR_CODE_DRM_PROVISIONING_FAILED))
        assertEquals(WidevineStep.FORMAT, widevineFailure(PlaybackException.ERROR_CODE_DRM_CONTENT_ERROR))
        assertEquals(WidevineStep.FAILED, widevineFailure(-1))
    }

    private class Session : LocalTrialBackend, LocalTrialTimer {
        var gate = WidevineStartGate()
        val engine = LocalTrialEngine(this, this)
        var timeout = 0
        var timeoutMs = 0L
        var starts = 0
        var releases = 0
        var failPrepare = false
        var failResume = false
        fun startWhenReady() = gate.takeStart(engine.snapshot.phase, hasSafeOutput()).also { if (it) starts++ }
        override fun hasSafeOutput() = true
        override fun preparationTimeout(defaultMs: Long) = 30_000L
        override fun prepareAndPlay(index: Int) { check(!failPrepare) }
        override fun pause() = Unit
        override fun resume(): ResumeOutcome {
            check(!failResume)
            if (gate.requestResume()) starts++
            return ResumeOutcome.PREPARING
        }
        override fun stopAndReleaseSession() { gate.close(); releases++ }
        override fun currentPositionMs() = 0L
        override fun durationMs() = 0L
        override fun schedule(delayMs: Long, token: Int) { timeout = token; timeoutMs = delayMs }
        override fun cancel() = Unit
    }
}

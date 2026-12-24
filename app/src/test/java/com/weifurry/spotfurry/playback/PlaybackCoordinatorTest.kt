package com.weifurry.spotfurry.playback

import com.weifurry.spotfurry.presentation.player.SpotfurryState
import org.junit.Assert.*
import org.junit.Test

class PlaybackCoordinatorTest {
    private val hub = PlaybackCoordinator()
    private val track = WatchTrack(WatchPhase.PLAYING, "sample", "artist", 1200, 24000)

    @Test fun noPlaybackOrDemoUntilExplicitlySelected() {
        val state = SpotfurryState.initial(false)
        assertTrue(state.queue.isEmpty())
        assertNull(state.volumePercent)
        assertFalse(state.isPlaying || state.hasProgress || state.shouldPollSpotify)
        assertTrue(SpotfurryState.restoreSelection(state.saveSelection(), false).queue.isEmpty())
        assertTrue(SpotfurryState.restoreSelection("bad json", true).queue.isEmpty())
        state.loadPlaylist(state.playlists.first())
        assertTrue(state.isPlaying)
        assertEquals(72, state.volumePercent)
        state.leaveDemo(false)
        assertFalse(state.isPlaying)
        assertTrue(state.queue.isEmpty())
        state.loadPlaylist(state.playlists.last())
        state.leaveDemo(true)
        assertTrue(state.shouldPollSpotify && state.isSpotifyNotice)
        assertFalse(state.isPlaying)
    }

    @Test fun onlyRealVisibleSourcesMayPollAndNeverWhileWatchIsActive() {
        val choices = listOf(true, false)
        for (watch in choices) for (remote in choices) for (demo in choices) {
            for (visible in choices) for (awake in choices) {
                val plan = playbackPlan(watch, remote, demo, visible, awake)
                assertEquals(visible && awake && remote && !watch, plan.pollRemote)
                assertEquals(visible && awake && demo && !remote && !watch, plan.tickDemo)
                if (watch) assertEquals(HomeSource.WATCH, plan.source)
                assertFalse(plan.tickDemo && plan.pollRemote)
            }
        }
    }

    @Test fun stopOfPreviousOwnerCanPublishTerminalStateWithoutClearingNewOwner() {
        var stops = 0
        var pauses = 0
        lateinit var a: PlaybackCoordinator.Publisher
        a = hub.Publisher(WatchSource.SAMPLE, { stops++; a.update(null) }, {})
        val b = hub.Publisher(WatchSource.DOCUMENT, {}, { pauses++ })
        a.update(track)
        val oldId = hub.active.value!!.id
        a.update(track.copy(phase = WatchPhase.PAUSED))
        assertEquals(oldId, hub.active.value!!.id)
        b.update(track)
        val fresh = hub.active.value!!
        assertEquals(1, stops)
        assertEquals(WatchSource.DOCUMENT, fresh.source)
        assertNotEquals(oldId, fresh.id)
        hub.pause(oldId)
        hub.stop(oldId)
        assertEquals(0, pauses)
        hub.pause(fresh.id)
        assertEquals(1, pauses)
        a.close()
        a.update(track)
        assertEquals(fresh, hub.active.value)
        b.close()
        assertNull(hub.active.value)
    }

    @Test fun lateProgressDoesNotStealFocusAndIdleDoesNotStartAnEngine() {
        val a = hub.Publisher(WatchSource.SAMPLE, {}, {})
        val b = hub.Publisher(WatchSource.DOCUMENT, {}, {})
        a.update(null)
        b.update(null)
        assertNull(hub.active.value)
        a.update(track)
        b.update(track)
        a.update(track.copy(positionMs = 3300))
        a.update(null)
        assertEquals(WatchSource.DOCUMENT, hub.active.value!!.source)
        b.update(null)
        assertNull(hub.active.value)
    }

    @Test fun newSessionNeverAcceptsAnOldButtonOrAnInvalidPosition() {
        var stops = 0
        val a = hub.Publisher(WatchSource.DOCUMENT, { stops++ }, { fail("not playing") })
        a.update(track.copy(positionMs = 30_000))
        val old = hub.active.value!!
        assertEquals(24_000L, old.track.positionMs)
        a.update(null)
        a.update(track.copy(phase = WatchPhase.WAITING, positionMs = -1, durationMs = -1))
        val now = hub.active.value!!
        assertEquals(0L, now.track.positionMs)
        assertEquals(0L, now.track.durationMs)
        hub.pause(now.id)
        hub.stop(old.id)
        assertEquals(0, stops)
        hub.stop(now.id)
        assertEquals(1, stops)
    }

    @Test fun batteryObservationNeverClaimsAppConsumption() {
        val first = BatteryReading(1_000L, 88, 225_900, false)
        val end = BatteryReading(65_000L, 87, 224_800, false)
        val text = describeBatteryChange(first, end)
        assertTrue(text.contains("1 分 4 秒") && text.contains("1100 µAh") && text.contains("整机"))
        assertFalse(describeBatteryChange(first, end.copy(pluggedIn = true)).contains("µAh"))
        assertFalse(describeBatteryChange(first, end.copy(chargeMicroAh = null)).contains("µAh"))
        assertFalse(describeBatteryChange(first, end.copy(chargeMicroAh = 230_000)).contains("µAh"))
        assertFalse(describeBatteryChange(first, first).contains("µAh"))
    }
}

package com.weifurry.spotfurry.presentation.routes

import com.weifurry.spotfurry.presentation.model.RepeatMode
import com.weifurry.spotfurry.presentation.model.Track
import com.weifurry.spotfurry.presentation.player.SpotfurryState
import org.junit.Assert.*
import org.junit.Test

class PlayerPrimaryActionTest {
    @Test fun idleAndNoticesOpenThePickerWithoutStartingOrSwitchingSources() {
        val state = SpotfurryState.initial()
        var opened = 0
        fun choose() {
            val wasRemote = state.isSpotifyPlayback
            val button = state.primaryAction({ opened++ }, { error("unexpected play") })
            assertTrue(button.enabled)
            assertEquals("浏览并选择歌曲", button.label)
            button.click()
            assertFalse(state.isPlaying)
            assertEquals(wasRemote, state.isSpotifyPlayback)
        }
        choose()
        state.openSpotifyRemote(1L, 0L)
        choose()
        state.showSpotifyPlaybackNotice("选些内容来播放", "上滑浏览音乐")
        choose()
        state.disconnectSpotify("已退出")
        choose()
        assertEquals(4, opened)
    }

    @Test fun activeItemsToggleOnlyTheirTransportAndKeepRestrictions() {
        val state = SpotfurryState.preview()
        var toggles = 0
        fun primary() = state.primaryAction({ error("unexpected navigation") }, { toggles++ })
        primary().click()
        fun sync(allowed: Boolean, blocked: Set<String> = emptySet()) = state.syncSpotifyPlayback(
            Track("one", "Title", "Artist", 120), 0f, false, false, RepeatMode.Off, 10, "Device",
            controlAllowed = allowed, disallowed = blocked, account = 1L
        )
        sync(true)
        assertEquals("播放", primary().label)
        assertTrue(primary().enabled)
        primary().click()
        sync(false)
        assertFalse(primary().enabled)
        sync(true, setOf("resuming"))
        assertFalse(primary().enabled)
        assertEquals(2, toggles)
    }
}

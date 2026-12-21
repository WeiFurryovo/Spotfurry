package com.weifurry.spotfurry.data.spotify

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SpotifyPlaybackClientTest {
    private val client = SpotifyPlaybackClient()

    private fun read(device: String, position: String = "90000") =
        requireNotNull(
            client.decodePlayback(
                """{
                    "item":{"name":"Test","duration_ms":180000,"artists":[{"name":"Artist"}]},
                    "is_playing":true,"progress_ms":$position,"device":$device,"unknown":1
                }"""
            )
        )

    @Test
    fun nullableProgressDoesNotDiscardTrackOrImplyZero() {
        val playback = read("null", position = "null")
        assertEquals("Test", playback.title)
        assertTrue(playback.isPlaying)
        assertNull(playback.progress)
        assertNull(playback.volumePercent)
    }

    @Test
    fun restrictedDeviceIsNotControllableEvenWithVolume() {
        val playback = read("""{"is_restricted":true,"supports_volume":true,"volume_percent":24}""")
        assertTrue(playback.restricted)
        assertNull(playback.volumePercent)
    }

    @Test
    fun supportedVolumePreservesMuteAndBoundsProgress() {
        val playback = read("""{"supports_volume":true,"volume_percent":0}""", position = "181000")
        assertFalse(playback.restricted)
        assertEquals(0, playback.volumePercent)
        assertEquals(1f, playback.progress)
    }

    @Test
    fun invalidAndUnsupportedVolumeDoesNotLeakToControls() {
        assertNull(read("""{"supports_volume":true,"volume_percent":101}""").volumePercent)
        assertNull(read("""{"supports_volume":false,"volume_percent":45}""").volumePercent)
        assertNull(read("""{"supports_volume":true,"volume_percent":null}""").volumePercent)
        assertNull(read("""{"volume_percent":12}""").volumePercent)
    }

    @Test
    fun noItemIsNotAPlayableSong() {
        assertNull(client.decodePlayback("""{"item":null,"progress_ms":null}"""))
    }
}

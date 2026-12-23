package com.weifurry.spotfurry.spotifynative

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SpotifyNativeTest {
    private class FakeNativeBackend : NativePlaybackBackend {
        var safeOutput = true
        var storedCreds = true
        var nativeLibAvailable = true
        var resumeAllowed = true

        val startedTracks = mutableListOf<Pair<NativeTrackItem, Int>>()
        var pauseCount = 0
        var resumeCount = 0
        var stopCount = 0
        var disconnectCount = 0

        override fun hasSafeOutput(): Boolean = safeOutput
        override fun hasStoredCredentials(): Boolean = storedCreds
        override fun isNativeLibraryAvailable(): Boolean = nativeLibAvailable

        override fun startTrack(item: NativeTrackItem, generation: Int) {
            startedTracks += item to generation
        }

        override fun pauseNative() {
            pauseCount += 1
        }

        override fun resumeNative(): Boolean {
            resumeCount += 1
            return resumeAllowed
        }

        override fun stopAndRelease(disconnectSession: Boolean) {
            stopCount += 1
            if (disconnectSession) disconnectCount += 1
        }
    }

    private val track1 =
        NativeTrackItem(
            uri = "spotify:track:4cOdK2wGLETKBW3PvgPWqT",
            title = "First Song",
            artist = "Artist A"
        )
    private val track2 =
        NativeTrackItem(
            uri = "spotify:track:0VjIjW4GlUZAMYd2vXMi3b",
            title = "Second Song",
            artist = "Artist B"
        )

    @Test
    fun deviceAuthClientParsesStartAndPollOutcomes() = runBlocking {
        var lastUrl = ""
        var nextReply =
            DeviceHttpReply(
                200,
                """
                {
                  "device_code": "dev-code-123",
                  "user_code": "ABCD12",
                  "verification_uri": "https://spotify.com/pair",
                  "verification_uri_complete": "https://spotify.com/pair?code=ABCD12",
                  "expires_in": 600,
                  "interval": 5
                }
                """.trimIndent()
            )

        val client =
            SpotifyDeviceAuthClient(
                post = { url, _ ->
                    lastUrl = url
                    nextReply
                },
                nowMs = { 1_000_000L },
                dispatcher = Dispatchers.Unconfined
            )

        val started = client.startAuthorization().getOrThrow()
        assertEquals(SpotifyDeviceAuthClient.DEVICE_AUTHORIZE_URL, lastUrl)
        assertEquals("dev-code-123", started.deviceCode)
        assertEquals("ABCD12", started.userCode)
        assertEquals("https://spotify.com/pair?code=ABCD12", started.verificationUriComplete)
        assertEquals(1_600_000L, started.expiresAtMs)
        assertEquals(5, started.intervalSeconds)

        nextReply = DeviceHttpReply(400, """{"error":"authorization_pending"}""")
        assertEquals(DevicePollOutcome.Pending, client.pollToken(started.deviceCode))

        nextReply = DeviceHttpReply(400, """{"error":"slow_down"}""")
        assertEquals(DevicePollOutcome.SlowDown, client.pollToken(started.deviceCode))

        nextReply = DeviceHttpReply(400, """{"error":"access_denied"}""")
        assertEquals(DevicePollOutcome.Denied, client.pollToken(started.deviceCode))

        nextReply = DeviceHttpReply(400, """{"error":"expired_token"}""")
        assertEquals(DevicePollOutcome.Expired, client.pollToken(started.deviceCode))

        nextReply =
            DeviceHttpReply(
                200,
                """{"access_token":"BQ-test-token","token_type":"Bearer","expires_in":3600}"""
            )
        assertEquals(
            DevicePollOutcome.Authorized("BQ-test-token"),
            client.pollToken(started.deviceCode)
        )
    }

    @Test
    fun deviceAuthRejectsNonHttpsVerificationUrl() = runBlocking {
        val client =
            SpotifyDeviceAuthClient(
                post = { _, _ ->
                    DeviceHttpReply(
                        200,
                        """
                        {
                          "device_code": "dev-1",
                          "user_code": "XYZ999",
                          "verification_uri": "http://insecure.example/pair",
                          "expires_in": 300,
                          "interval": 5
                        }
                        """.trimIndent()
                    )
                },
                dispatcher = Dispatchers.Unconfined
            )
        assertTrue(client.startAuthorization().isFailure)
    }

    @Test
    fun deviceAuthUsesPureStreamingScopeAndFormatsNonPremiumError() {
        assertEquals("streaming", SpotifyDeviceAuthClient.DEVICE_STREAMING_SCOPES)
        val freeMsg = formatNativeLibrespotError("NON_PREMIUM:free")
        assertTrue(freeMsg.contains("免费账号（free）"))
        assertTrue(freeMsg.contains("Premium"))
        assertTrue(formatNativeLibrespotError("PremiumAccountRequired").contains("Premium"))
    }

    @Test
    fun watchDrmReportFormatsSupportedAndUnsupportedStates() {
        val supported =
            WatchDrmReport(
                widevineSupported = true,
                widevineMp4AudioSupported = true,
                securityLevel = "L3",
                vendor = "Google",
                version = "16.0.0",
                abis = "armeabi-v7a",
                nativeCoreLoaded = true
            ).summary()
        assertTrue(supported.contains("Widevine：支持（L3 · 支持 audio/mp4）"))
        assertTrue(supported.contains("Google / 16.0.0"))
        assertTrue(supported.contains("armeabi-v7a"))

        val unsupported =
            WatchDrmReport(
                widevineSupported = false,
                widevineMp4AudioSupported = false,
                securityLevel = null,
                vendor = null,
                version = null,
                abis = "armeabi-v7a",
                nativeCoreLoaded = true
            ).summary()
        assertTrue(unsupported.contains("Widevine：不支持"))
    }

    @Test
    fun trackUriValidatorAcceptsStandardTrackAndEpisodeOnly() {
        assertTrue(isPlayableSpotifyTrackUri("spotify:track:4cOdK2wGLETKBW3PvgPWqT"))
        assertTrue(isPlayableSpotifyTrackUri("spotify:episode:512ojhOuo1ktJprKbVcKyQ"))
        assertFalse(isPlayableSpotifyTrackUri("spotify:playlist:37i9dQZF1DXcBWIGoYBM5M"))
        assertFalse(isPlayableSpotifyTrackUri("spotify:local:artist:album:title:120"))
        assertFalse(isPlayableSpotifyTrackUri("https://open.spotify.com/track/4cOdK2wGLETKBW3PvgPWqT"))
    }

    @Test
    fun unpairedAndHeadphoneGuardsBlockSpeakerPlayback() {
        val backend = FakeNativeBackend().apply { storedCreds = false }
        val machine = SpotifyNativeStateMachine(backend)

        assertEquals(NativePlaybackPhase.UNPAIRED, machine.snapshot.phase)
        machine.playQueue(listOf(track1), 0)
        assertEquals(NativePlaybackPhase.UNPAIRED, machine.snapshot.phase)
        assertTrue(backend.startedTracks.isEmpty())

        // Pair succeeded, but no headphones connected -> must block playback.
        backend.storedCreds = true
        backend.safeOutput = false
        machine.onPairingSucceeded()
        assertEquals(NativePlaybackPhase.IDLE, machine.snapshot.phase)
        assertTrue(machine.snapshot.paired)

        machine.playQueue(listOf(track1), 0)
        assertEquals(NativePlaybackPhase.HEADPHONES, machine.snapshot.phase)
        assertTrue(backend.startedTracks.isEmpty())
        assertEquals(1, backend.stopCount)
    }

    @Test
    fun queuePlaybackAutoAdvancesAndReleasesAtQueueEnd() {
        val backend = FakeNativeBackend()
        val machine = SpotifyNativeStateMachine(backend)

        machine.playQueue(listOf(track1, track2), 0)
        assertEquals(NativePlaybackPhase.CONNECTING, machine.snapshot.phase)
        assertTrue(machine.snapshot.holdsWakeLock)
        assertEquals(1, backend.startedTracks.size)
        val gen1 = backend.startedTracks[0].second

        machine.onBackendTrackLoaded(gen1)
        assertEquals(NativePlaybackPhase.LOADING, machine.snapshot.phase)

        machine.onNativeEvent("TRACK", track1.uri, "First Song", "Artist A", 0L, 213_000L, "")
        machine.onNativeEvent("PLAYING", track1.uri, "", "", 1_200L, 0L, "")
        assertEquals(NativePlaybackPhase.PLAYING, machine.snapshot.phase)
        assertEquals(213_000L, machine.snapshot.durationMs)
        assertEquals(1_200L, machine.snapshot.positionMs)

        // Position advances while playing, then freezes on pause.
        machine.onNativeEvent("POSITION", track1.uri, "", "", 45_000L, 0L, "")
        assertEquals(45_000L, machine.snapshot.positionMs)

        machine.pause()
        assertEquals(NativePlaybackPhase.PAUSED, machine.snapshot.phase)
        assertFalse(machine.snapshot.holdsWakeLock)

        // Late POSITION or PLAYING while explicitly PAUSED must be ignored.
        machine.onNativeEvent("POSITION", track1.uri, "", "", 50_000L, 0L, "")
        machine.onNativeEvent("PLAYING", track1.uri, "", "", 51_000L, 0L, "")
        assertEquals(NativePlaybackPhase.PAUSED, machine.snapshot.phase)
        assertEquals(45_000L, machine.snapshot.positionMs)

        machine.resume()
        assertEquals(NativePlaybackPhase.PLAYING, machine.snapshot.phase)
        assertTrue(machine.snapshot.holdsWakeLock)

        // Track 1 ends -> auto-advances to Track 2.
        machine.onNativeEvent("ENDED", track1.uri, "", "", 0L, 0L, "")
        assertEquals(NativePlaybackPhase.CONNECTING, machine.snapshot.phase)
        assertEquals(track2.uri, machine.snapshot.trackUri)
        assertEquals(1, machine.snapshot.queueIndex)
        assertEquals(2, backend.startedTracks.size)

        // Stale event from Track 1 must be ignored after advancing to Track 2.
        machine.onNativeEvent("POSITION", track1.uri, "", "", 212_000L, 0L, "")
        assertEquals(0L, machine.snapshot.positionMs)

        // Track 2 finishes -> releases session and enters ENDED.
        machine.onNativeEvent("TRACK", track2.uri, "Second Song", "Artist B", 0L, 180_000L, "")
        machine.onNativeEvent("PLAYING", track2.uri, "", "", 500L, 0L, "")
        machine.onNativeEvent("ENDED", track2.uri, "", "", 0L, 0L, "")

        assertEquals(NativePlaybackPhase.ENDED, machine.snapshot.phase)
        assertFalse(machine.snapshot.active)
        assertFalse(machine.snapshot.holdsWakeLock)
        assertEquals(180_000L, machine.snapshot.positionMs)
        assertEquals(1, backend.stopCount)
    }

    @Test
    fun focusLossDisconnectAndClearCredentialsCleanUpProperly() {
        val backend = FakeNativeBackend()
        val machine = SpotifyNativeStateMachine(backend)

        machine.playQueue(listOf(track1, track2), 0)
        machine.onNativeEvent("PLAYING", track1.uri, "", "", 8_000L, 0L, "")

        // Audio focus loss pauses explicitly without auto-resuming.
        machine.onAudioFocusLost()
        assertEquals(NativePlaybackPhase.PAUSED, machine.snapshot.phase)
        assertEquals(1, backend.pauseCount)

        // Unplugging headphones while paused stops immediately and blocks resume.
        backend.safeOutput = false
        machine.resume()
        assertEquals(NativePlaybackPhase.HEADPHONES, machine.snapshot.phase)
        assertEquals(0, backend.resumeCount)
        assertEquals(1, backend.stopCount)

        // Reconnect headphones, start again, then clear credentials -> disconnects session.
        backend.safeOutput = true
        machine.replayCurrent()
        machine.onNativeEvent("PLAYING", track1.uri, "", "", 1_000L, 0L, "")
        machine.clearCredentials()
        assertEquals(NativePlaybackPhase.UNPAIRED, machine.snapshot.phase)
        assertFalse(machine.snapshot.paired)
        assertEquals(1, backend.disconnectCount)
    }

    @Test
    fun unavailableEventSurfacesDiagnosticDetailVerbatim() {
        val backend = FakeNativeBackend()
        val machine = SpotifyNativeStateMachine(backend)
        val diagnostic = "Spotify 拒发 AudioKey [cc=US type=premium]"

        machine.playQueue(listOf(track1), 0)
        val gen1 = backend.startedTracks.last().second
        machine.onBackendTrackLoaded(gen1)
        assertEquals(NativePlaybackPhase.LOADING, machine.snapshot.phase)

        machine.onNativeEvent(
            kind = "UNAVAILABLE",
            trackUri = track1.uri,
            title = "",
            artist = "",
            positionMs = 0L,
            durationMs = 0L,
            detail = diagnostic
        )

        assertEquals(NativePlaybackPhase.FAILED, machine.snapshot.phase)
        assertEquals(diagnostic, machine.snapshot.detail)
        assertFalse(machine.snapshot.active)
        assertFalse(machine.snapshot.holdsWakeLock)
        assertEquals(0L, machine.snapshot.positionMs)
        assertEquals(1, backend.stopCount)
        assertEquals(0, backend.disconnectCount)

        // Stale native events after UNAVAILABLE must not overwrite the diagnostic detail.
        machine.onNativeEvent("PLAYING", track1.uri, "", "", 1_500L, 0L, "")
        assertEquals(NativePlaybackPhase.FAILED, machine.snapshot.phase)
        assertEquals(diagnostic, machine.snapshot.detail)

        // Also verify clean transition out of PLAYING.
        machine.replayCurrent()
        machine.onNativeEvent("PLAYING", track1.uri, "", "", 12_000L, 0L, "")
        assertEquals(NativePlaybackPhase.PLAYING, machine.snapshot.phase)

        machine.onNativeEvent(
            kind = "UNAVAILABLE",
            trackUri = track1.uri,
            title = "",
            artist = "",
            positionMs = 12_000L,
            durationMs = 0L,
            detail = diagnostic
        )

        assertEquals(NativePlaybackPhase.FAILED, machine.snapshot.phase)
        assertEquals(diagnostic, machine.snapshot.detail)
        assertFalse(machine.snapshot.active)
        assertFalse(machine.snapshot.holdsWakeLock)
        assertEquals(0L, machine.snapshot.positionMs)
        assertEquals(2, backend.stopCount)
        assertEquals(0, backend.disconnectCount)
    }
}

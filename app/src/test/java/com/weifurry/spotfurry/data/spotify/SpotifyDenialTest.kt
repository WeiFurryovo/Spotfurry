package com.weifurry.spotfurry.data.spotify

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SpotifyDenialTest {
    private val refusal = "Check settings on https://developer.spotify.com/dashboard, the user may not be registered."

    @Test fun documentedPlainTextMapsToFixedHintsWithoutReauthorization() {
        val category = denialFor("\r\n$refusal\n", null)
        assertEquals(Denial.ALLOWLIST, category)
        val error = SpotifyApiException(403, category)
        for (hint in listOf(error.spotifyAlbumHint(), error.spotifyLibraryHint(), error.connectDeviceHint(),
            IllegalStateException("private", error).spotifyHint())) {
            assertTrue(hint.contains("允许名单"))
            assertTrue(hint.contains("403"))
            assertFalse(hint.contains("重新授权"))
            assertFalse(hint.contains("developer.spotify.com"))
            assertFalse(hint.contains("private"))
        }
    }

    @Test fun anUnrelatedDenialIsNotProofOfMissingAccessOrScope() {
        for (body in listOf("", "Forbidden", "user may not be registered.", "<html>$refusal</html>",
            "$refusal\nprivate", refusal.replace("spotify.com", "invalid.example"),
            """{"error":{"message":"private"}}""")) {
            val category = denialFor(body, null)
            assertEquals(Denial.UNKNOWN, category)
            val hint = SpotifyApiException(403, category).spotifyAlbumHint()
            assertTrue(hint.contains("403"))
            assertFalse(hint.contains("private") || hint.contains("允许名单") || hint.contains("授权"))
        }
    }

    @Test fun explicitScopeChallengeAndStructuredErrorsRemainDistinct() {
        assertEquals(Denial.SCOPE, denialFor(refusal, "Bearer error=\"insufficient_scope\""))
        for ((reason, expected) in listOf("DEVICE_NOT_CONTROLLABLE" to Denial.DEVICE,
            "PREMIUM_REQUIRED" to Denial.PREMIUM, "CONTEXT_DISALLOW" to Denial.CONTEXT)) {
            assertEquals(expected, denialFor("""{"error":{"reason":"$reason","message":"private"}}""", null))
        }
        assertEquals(Denial.SCOPE, denialFor("""{"error":{"message":"Insufficient client scope"}}""", null))
    }
}

package com.weifurry.spotfurry.diagnostics

import android.media.NotProvisionedException
import android.media.ResourceBusyException
import android.media.UnsupportedSchemeException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class WatchDrmProbeTest {
    private class FakeDrm(
        val unsupported: String? = null,
        val failAt: String? = null
    ) : WidevineBackend, WidevineDrm {
        val calls = mutableListOf<String>()
        private val session = byteArrayOf(1)

        private fun record(step: String) {
            calls += step
            check(step != failAt) { "private device detail" }
        }

        override fun supports(mimeType: String?): Boolean {
            val query = mimeType ?: "scheme"
            record(query)
            return query != unsupported
        }

        override fun create() = apply { record("create") }
        override fun property(name: String) = name.also { record(name) }
        override fun openSession() = session.also { record("open") }
        override fun closeSession(id: ByteArray) {
            assertSame(session, id)
            record("close")
        }
        override fun close() = record("release")
    }

    @Test fun inspectionReadsPropertiesAndReleasesWithoutOpeningASession() {
        val fake = FakeDrm()
        val report = WatchDrmProbe.inspect(fake, "test-abi")
        assertTrue(report.widevineSupported)
        assertTrue(report.widevineMp4AudioSupported)
        assertEquals("test-abi", report.abis)
        assertEquals(
            listOf("scheme", "audio/mp4", "create", "securityLevel", "vendor", "version", "release"),
            fake.calls
        )
    }

    @Test fun unavailablePropertyKeepsOtherResultsAndReleasesDrm() {
        val fake = FakeDrm(failAt = "securityLevel")
        val report = WatchDrmProbe.inspect(fake, "abi")
        assertTrue(report.widevineSupported)
        assertTrue(report.widevineMp4AudioSupported)
        assertTrue(report.summary().contains("未知等级"))
        assertEquals("vendor", report.vendor)
        assertEquals("version", report.version)
        assertEquals("release", fake.calls.last())
    }

    @Test fun inspectionDistinguishesFailedQueriesFromNegativeAnswers() {
        val scheme = WatchDrmProbe.inspect(FakeDrm(failAt = "scheme"), "abi")
        assertTrue(scheme.summary().contains("Widevine：未知"))
        assertFalse(scheme.summary().contains("未检测到"))
        val audio = WatchDrmProbe.inspect(FakeDrm(failAt = "audio/mp4"), "abi")
        assertTrue(audio.widevineSupported)
        assertTrue(audio.summary().contains("audio/mp4 未知"))
        assertFalse(audio.summary().contains("不支持 audio/mp4"))
        assertFalse(audio.summary().contains("private device detail"))
        val unsupported = WatchDrmProbe.inspect(FakeDrm(unsupported = "audio/mp4"), "abi")
        assertTrue(unsupported.summary().contains("不支持 audio/mp4"))
    }

    @Test fun negativeAnswersSkipCreation() {
        val scheme = FakeDrm(unsupported = "scheme")
        assertEquals(WidevineSessionStatus.UNSUPPORTED, WatchDrmProbe.testSession(scheme))
        assertEquals(listOf("scheme"), scheme.calls)
        val audio = FakeDrm(unsupported = "audio/mp4")
        assertEquals(WidevineSessionStatus.AUDIO_UNSUPPORTED, WatchDrmProbe.testSession(audio))
        assertEquals(listOf("scheme", "audio/mp4"), audio.calls)
    }

    @Test fun successfulTestOpensAndClosesOnceBeforeRelease() {
        val fake = FakeDrm()
        val result = WatchDrmProbe.testSession(fake)
        assertEquals(WidevineSessionStatus.READY, result)
        assertEquals(listOf("scheme", "audio/mp4", "create", "open", "close", "release"), fake.calls)
        assertTrue(result.detail.contains("不代表 Spotify 已授权"))
    }

    @Test fun failuresReleaseOnlyAcquiredResourcesAndNeverReportSuccess() {
        val steps = listOf("scheme", "audio/mp4", "create", "open", "close", "release")
        for ((index, step) in steps.withIndex()) {
            val fake = FakeDrm(failAt = step)
            assertEquals(step, WidevineSessionStatus.FAILED, WatchDrmProbe.testSession(fake))
            val expected = steps.take(index + 1) + when (step) {
                "open", "close" -> listOf("release")
                else -> emptyList()
            }
            assertEquals(step, expected, fake.calls)
        }
    }

    @Test fun mapsPlatformFailuresWithoutConstructingAndroidStubs() {
        val cases = mapOf(
            UnsupportedSchemeException::class.java to WidevineSessionStatus.UNSUPPORTED,
            NotProvisionedException::class.java to WidevineSessionStatus.NEEDS_PROVISIONING,
            ResourceBusyException::class.java to WidevineSessionStatus.BUSY,
            IllegalStateException::class.java to WidevineSessionStatus.FAILED
        )
        for ((type, status) in cases) {
            assertEquals(status, WatchDrmProbe.sessionFailure(type))
        }
    }
}

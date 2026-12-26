package com.weifurry.spotfurry.stream

import androidx.media3.common.PlaybackException
import com.weifurry.spotfurry.audio.TrialPhase
import com.weifurry.spotfurry.playback.*
import com.weifurry.spotfurry.widevine.WidevineStartGate
import java.io.IOException
import java.net.URI
import java.security.cert.Certificate
import javax.net.ssl.HttpsURLConnection
import org.junit.Assert.*
import org.junit.Test

class OnlineStreamTest {
    private val base = "https://media.example.invalid/signal/test.m3u8"
    private val server = "https://license.example.invalid/issue"
    private val input = OnlineInput.selected(base)!!
    private val segment = "https://media.example.invalid/signal/chunk.m4s"

    @Test fun sourcesAreExplicitAndCannotFallBackAfterInvalidLicense() {
        assertEquals(StreamFormat.HLS, input.format)
        assertEquals(StreamFormat.DASH, OnlineInput.selected(base.replace(".m3u8", ".MPD"), server)!!.format)
        assertNull(input.license)
        assertNull(input.sample)
        assertNull(OnlineInput.selected(base, ""))
        for (bad in listOf("ftp://media.example.invalid/file.mpd", "$base?token=x", "$base#secret",
            "https://open.spotify.com/music.mpd", "https://localhost/a.mpd", "https://192.168.1.1/test.mpd",
            "https://user@media.example.invalid/audio.m3u8", "content://file/music.m3u8")) {
            assertNull(OnlineInput.selected(bad))
            assertNull(OnlineInput.selected(base, bad))
        }
        assertNull(OnlineInput.selected("https://media.example.invalid/file.mp3"))
        assertFalse(OnlineInput.selected(base, server).toString().contains("example"))
    }

    @Test fun presetsAreDistinctAndResolveWithoutNetwork() {
        assertEquals(3, StreamSample.entries.size)
        StreamSample.entries.forEach { sample ->
            val selection = sample.input()
            assertEquals(sample, selection.sample)
            assertEquals(sample == StreamSample.WIDEVINE, selection.license != null)
            assertTrue(selection.permits(selection.manifest))
            assertEquals(selection.label, OnlineInput.selected(sample.url, sample.license)!!.label)
        }
    }

    @Test fun testLicenseCanOnlyUseTheConfirmedPublicProfileForTheExactSample() {
        val preset = StreamSample.WIDEVINE.input()
        val path = preset.license.toString()
        val allowed = "$path?pX=publicTest"
        assertEquals(URI(allowed), preset.confirmedDemoLicense(allowed))
        assertNull(OnlineInput.selected(base, path)!!.confirmedDemoLicense(allowed))
        assertNull(OnlineInput.selected(StreamSample.WIDEVINE.url, server)!!.confirmedDemoLicense(allowed))
        for (bad in listOf(null, path, "$allowed#other", "$allowed&next=bad", "$path?session=abc",
            "$path/other?pX=demo", allowed.replace("https", "http"), allowed.replace("https://", "https://user@"),
            allowed.replace(".com/", ".com.invalid/"))) assertNull(preset.confirmedDemoLicense(bad))
    }

    @Test fun secondaryRequestsAreSameHostHttpsOnly() {
        val transport = StreamTransport(input, { error("unexpected connection") }, { false })
        for (bad in listOf("file:///dev/null", "content://example/doc/one", "http://media.example.invalid/chunk",
            "https://other.invalid/audio.m3u8", "$segment?foo=bar", "$segment#foo", "data:text/plain,abc",
            "https://user@media.example.invalid/chunk", "https://media.example.invalid:444/part.ts")) {
            assertEquals(StreamIssue.ADDRESS, assertThrows(StreamFailure::class.java) { transport.open(bad, 0, -1) }.issue)
        }
        assertEquals(StreamIssue.ADDRESS, assertThrows(StreamFailure::class.java) {
            StreamTransport(input, { error("unexpected connection") }, { true }).open(segment, 0, -1)
        }.issue)
    }

    @Test fun byteRangesUseExactOffsetsAndDoNotForwardCredentials() {
        val http = Stub(206, "bytes 616-619/900", 4)
        StreamTransport(input, { assertEquals(URI(segment), it); http }, { false }).use { stream ->
            assertEquals(4L, stream.open(segment, 616, 4))
            assertEquals("bytes=616-619", http.getRequestProperty("Range"))
            assertFalse(http.instanceFollowRedirects || http.useCaches)
            assertNull(http.getRequestProperty("Cookie"))
            assertNull(http.getRequestProperty("Authorization"))
            val bytes = ByteArray(8)
            assertEquals(4, stream.read(bytes, 0, 8))
            assertEquals(-1, stream.read(bytes, 0, 1))
            assertEquals(0, stream.read(bytes, 0, 0))
        }
        assertTrue(http.disconnected)
    }

    @Test fun hlsMayReopenAtAnOffsetAndUnknownSizeStreamsCanEnd() {
        val first = Stub(200, null, -1)
        val second = Stub(206, "bytes 4-7/8", 4)
        val requests = ArrayDeque(listOf(first, second))
        val stream = StreamTransport(input, { requests.removeFirst() }, { false })
        stream.use {
            assertEquals(-1L, it.open(base, 0, -1))
            assertEquals(4, it.read(ByteArray(4), 0, 4))
            assertEquals(-1, it.read(ByteArray(2), 0, 2))
        }
        stream.use {
            assertEquals(4L, it.open(segment, 4, -1))
            assertEquals("bytes=4-", second.getRequestProperty("Range"))
        }
        assertTrue(first.disconnected && second.disconnected)
    }

    @Test fun invalidRangePartialAndOversizedManifestFailClosed() {
        for (stub in listOf(Stub(200, null, 4), Stub(206, "bytes 0-3/20", 4), Stub(206, "bytes 4-6/20", 3),
            Stub(206, null, 4))) {
            val e = assertThrows(StreamFailure::class.java) { StreamTransport(input, { stub }, { false }).open(segment, 4, 4) }
            assertEquals(StreamIssue.RANGE, e.issue)
            assertTrue(stub.disconnected && !stub.readBody)
        }
        val stream = StreamTransport(input, { Stub(200, null, 20) }, { false })
        stream.use {
            it.open(base, 0, -1)
            it.read(ByteArray(5), 0, 5)
            assertEquals(StreamIssue.RANGE, assertThrows(StreamFailure::class.java) { it.read(ByteArray(1), 0, 1) }.issue)
        }
        val tooLarge = Stub(200, null, 1_048_577)
        assertEquals(StreamIssue.MANIFEST, assertThrows(StreamFailure::class.java) {
            StreamTransport(input, { tooLarge }, { false }).open(base, 0, -1)
        }.issue)
        assertFalse(tooLarge.readBody)
    }

    @Test fun serverFailuresAreRedactedAndDoNotFollowRedirects() {
        for ((code, issue) in mapOf(301 to StreamIssue.REDIRECT, 307 to StreamIssue.REDIRECT, 403 to StreamIssue.DENIED,
            404 to StreamIssue.MISSING, 416 to StreamIssue.RANGE, 429 to StreamIssue.LIMITED, 503 to StreamIssue.NETWORK)) {
            val stub = Stub(code, null, -1)
            val e = assertThrows(StreamFailure::class.java) { StreamTransport(input, { stub }, { false }).open(base, 0, -1) }
            assertEquals(issue, streamIssue(PlaybackException.ERROR_CODE_IO_UNSPECIFIED, IOException("wrapper", e)))
            assertFalse(e.message!!.contains("example"))
            assertTrue(stub.disconnected && !stub.readBody)
        }
    }

    @Test fun clearSourceCannotBeStartedByAProtectedTrackOrStaleCallback() {
        val gate = WidevineStartGate(requiresLicense = false)
        gate.onProtectedAudio()
        gate.onLicense()
        assertFalse(gate.prepared)
        gate.onClearAudio()
        assertFalse(gate.takeStart(TrialPhase.PAUSED, true))
        assertFalse(gate.takeStart(TrialPhase.PREPARING, false))
        assertTrue(gate.takeStart(TrialPhase.PREPARING, true))
        assertFalse(gate.takeStart(TrialPhase.PREPARING, true))
        gate.close()
        gate.onClearAudio()
        assertFalse(gate.requestResume())
        val protected = WidevineStartGate()
        protected.onClearAudio()
        protected.onLicense()
        assertFalse(protected.prepared)
    }

    @Test fun playbackStateAloneNeverReportsActualAudioProgress() {
        val monitor = StreamMonitor(input) {}
        monitor.update(TrialPhase.PREPARING)
        monitor.track()
        assertEquals(StreamStage.BUFFERING, monitor.report.stage)
        monitor.update(TrialPhase.PLAYING)
        assertEquals(StreamStage.VERIFYING, monitor.report.stage)
        repeat(4) { assertFalse(monitor.sampleHead(45)) }
        assertTrue(monitor.sampleHead(45))
        assertFalse(monitor.report.advanced)
        monitor.update(TrialPhase.FAILED, StreamIssue.NO_OUTPUT)
        monitor.advancing()
        assertEquals(StreamIssue.NO_OUTPUT, monitor.report.failure)
    }

    @Test fun advancingHeadAndCallbacksRequireTheCurrentPlayingSegment() {
        val monitor = StreamMonitor(StreamSample.WIDEVINE.input()) {}
        monitor.update(TrialPhase.PREPARING)
        monitor.track()
        assertEquals(StreamStage.LICENSE, monitor.report.stage)
        monitor.update(TrialPhase.PAUSED)
        monitor.licensed()
        monitor.advancing()
        assertEquals(StreamStage.PAUSED, monitor.report.stage)
        assertTrue(monitor.report.licensed)
        assertFalse(monitor.report.advanced)
        monitor.update(TrialPhase.PLAYING)
        monitor.sampleHead(120)
        monitor.sampleHead(4410)
        assertTrue(monitor.report.advanced)
        monitor.update(TrialPhase.PREPARING)
        monitor.update(TrialPhase.PREPARING)
        assertEquals(1, monitor.report.stalls)
        assertEquals(StreamStage.REBUFFERING, monitor.report.stage)
        monitor.update(TrialPhase.PLAYING)
        assertEquals(StreamStage.VERIFYING, monitor.report.stage)
        monitor.advancing()
        assertEquals(StreamStage.ADVANCING, monitor.report.stage)
        monitor.update(TrialPhase.HEADPHONES)
        monitor.licensed()
        monitor.track()
        assertEquals(StreamStage.DISCONNECTED, monitor.report.stage)
    }

    @Test fun onlineOwnershipRejectsStaleCommandsAndBlocksRemotePolling() {
        val hub = PlaybackCoordinator()
        val epoch = hub.remoteEpoch
        var paused = 0
        val channel = hub.Publisher(WatchSource.ONLINE, {}, { paused++ })
        channel.update(WatchTrack(WatchPhase.WAITING, "test", "", 0, 0))
        val id = hub.active.value!!.id
        hub.pause(id)
        assertEquals(1, paused)
        assertNull(hub.remoteEpoch)
        assertFalse(playbackPlan(true, true, true, true, true).pollRemote)
        channel.close()
        hub.pause(id)
        assertEquals(1, paused)
        assertNotEquals(epoch, hub.remoteEpoch)
    }

    private class Stub(val code: Int, val range: String?, val size: Long) : HttpsURLConnection(URI("https://example.invalid").toURL()) {
        var disconnected = false
        var readBody = false
        override fun getResponseCode() = code
        override fun getContentLengthLong() = size
        override fun getContentType() = "application/octet-stream"
        override fun getHeaderField(name: String?) = if (name == "Content-Range") range else null
        override fun getInputStream() = byteArrayOf(1, 2, 3, 4).inputStream().also { readBody = true }
        override fun connect() = Unit
        override fun disconnect() { disconnected = true }
        override fun usingProxy() = false
        override fun getCipherSuite() = "test"
        override fun getLocalCertificates(): Array<Certificate>? = null
        override fun getServerCertificates(): Array<Certificate> = emptyArray()
    }
}

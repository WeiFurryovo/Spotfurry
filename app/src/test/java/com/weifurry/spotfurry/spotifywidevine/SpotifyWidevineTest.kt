package com.weifurry.spotfurry.spotifywidevine

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.URL
import java.net.URLEncoder
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class SpotifyWidevineTest {
    private val sampleSpDc = "AQD1234567890abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ-_"

    @Test
    fun parseSpDcInputAcceptsBareCookieHeaderAndQuotedFormats() {
        assertEquals(sampleSpDc, parseSpDcInput(sampleSpDc))
        assertEquals(sampleSpDc, parseSpDcInput("  sp_dc=$sampleSpDc  "))
        assertEquals(sampleSpDc, parseSpDcInput("Cookie: sp_t=abc; sp_dc=$sampleSpDc; sp_key=xyz"))
        assertEquals(sampleSpDc, parseSpDcInput("\"sp_dc='$sampleSpDc'\""))
        assertNull(parseSpDcInput("too_short"))
        assertNull(parseSpDcInput("Cookie: sp_t=abc; other=12345678901234567890123456789012345"))
        assertNull(parseSpDcInput("sp_dc=bad value with spaces 1234567890123456789012345"))
    }

    @Test
    fun parseUserAgentInputValidatesSafeAscii() {
        assertNull(parseUserAgentInput(""))
        assertNull(parseUserAgentInput("   "))
        assertEquals(
            "Mozilla/5.0 Chrome/131.0",
            parseUserAgentInput("User-Agent: \"Mozilla/5.0 Chrome/131.0\"")
        )
        try {
            parseUserAgentInput("Bad\nHeader")
            fail("Expected InvalidUserAgentException")
        } catch (_: InvalidUserAgentException) {
            // Expected
        }
    }

    @Test
    fun totpV61IsDeterministicWithin30SecondWindowAndClockSkewApplied() {
        val codeA = SpotifyWebSessionClient.generateWebPlayerTotpV61(1_735_000_020_000L)
        val codeB = SpotifyWebSessionClient.generateWebPlayerTotpV61(1_735_000_029_000L)
        val codeNext = SpotifyWebSessionClient.generateWebPlayerTotpV61(1_735_000_050_000L)

        assertEquals(6, codeA.length)
        assertTrue(codeA.all { it.isDigit() })
        assertEquals(codeA, codeB)
        assertTrue(codeA != codeNext)

        assertEquals(0L, SpotifyWebSessionClient.computeClockOffsetMs(1_000_050_000L, 1_000_000_000L))
        assertEquals(
            300_000L,
            SpotifyWebSessionClient.computeClockOffsetMs(1_000_300_000L, 1_000_000_000L)
        )
    }

    @Test
    fun webSessionClientVerifiesCachesAndRefreshesTokens() {
        val store = InMemoryWidevineAuthStore()
        var now = 1_735_000_000_000L
        var tokenCalls = 0
        var clientTokenCalls = 0

        val transport =
            object : WidevineHttpTransport {
                override fun get(url: String, headers: Map<String, String>, timeoutMs: Int): WidevineHttpReply {
                    return when {
                        url.startsWith(SpotifyWebSessionClient.SERVER_TIME_URL) ->
                            WidevineHttpReply(200, """{"serverTime":1735000000}""".toByteArray())
                        url.startsWith(SpotifyWebSessionClient.WEB_TOKEN_URL) -> {
                            tokenCalls += 1
                            assertEquals("sp_dc=$sampleSpDc", headers["Cookie"])
                            assertTrue(url.contains("totpVer=61"))
                            WidevineHttpReply(
                                200,
                                """{"accessToken":"web-tok-$tokenCalls","accessTokenExpirationTimestampMs":${now + 3_600_000L}}"""
                                    .toByteArray()
                            )
                        }
                        else -> fail("Unexpected GET: $url").let { WidevineHttpReply(404, ByteArray(0)) }
                    }
                }

                override fun post(
                    url: String,
                    headers: Map<String, String>,
                    body: ByteArray,
                    timeoutMs: Int
                ): WidevineHttpReply {
                    assertEquals(SpotifyWebSessionClient.CLIENT_TOKEN_URL, url)
                    clientTokenCalls += 1
                    return WidevineHttpReply(
                        200,
                        """{"granted_token":{"token":"ct-$clientTokenCalls","expires_after_seconds":86400,"refresh_after_seconds":43200}}"""
                            .toByteArray()
                    )
                }
            }

        val client = SpotifyWebSessionClient(store, transport, nowMs = { now })
        val verified = client.verifyAndSaveSession("Cookie: sp_dc=$sampleSpDc")
        assertEquals("web-tok-1", verified.webAccessToken)
        assertEquals("ct-1", verified.clientToken)
        assertEquals(1, tokenCalls)
        assertEquals(1, clientTokenCalls)

        // Cached session returns without hitting network again.
        val cached = client.ensureSession()
        assertEquals("web-tok-1", cached.webAccessToken)
        assertEquals("ct-1", cached.clientToken)
        assertEquals(1, tokenCalls)
        assertEquals(1, clientTokenCalls)

        // Advance near web token expiry -> refreshes web token only, preserves client-token.
        now += 3_550_000L
        val refreshed = client.ensureSession()
        assertEquals("web-tok-2", refreshed.webAccessToken)
        assertEquals("ct-1", refreshed.clientToken)
        assertEquals(2, tokenCalls)
        assertEquals(1, clientTokenCalls)
    }

    @Test
    fun parseTrackPlaybackMediaSelectsLowestCencAndHandlesRelinking() {
        val body =
            """
            {
              "media": {
                "spotify:track:relinkedTargetId": {
                  "item": {
                    "metadata": {
                      "name": "Test Song",
                      "duration": "215000"
                    },
                    "manifest": {
                      "file_ids_mp4_cbcs": [
                        {"file_id": "aaaa1111", "format": 10, "bitrate": 64000}
                      ],
                      "file_ids_mp4": [
                        {"file_id": "not-hex!", "format": 10, "bitrate": 32000},
                        {"file_id": "BBBB2222", "format": 10, "bitrate": 256000},
                        {"file_id": "cccc3333", "format": 10, "bitrate": 128000}
                      ]
                    }
                  }
                }
              }
            }
            """.trimIndent()

        val info =
            SpotifyWidevineMediaClient.parseTrackPlaybackMediaJson(
                body = body,
                canonicalUri = "spotify:track:originalTrackId"
            )
        assertEquals("Test Song", info.name)
        assertEquals(215_000L, info.durationMs)
        val picked = info.selectCencForWidevine()
        assertNotNull(picked)
        assertEquals("cccc3333", picked!!.fileIdHex)
        assertEquals(128_000, picked.bitrate)
        assertEquals("file_ids_mp4", picked.formatKey)
    }

    @Test
    fun parseStorageResolveProtobufExtractsResultUrlsAndFileId() {
        val payload = ByteArrayOutputStream()
        // field 1 varint = 0 (CDN)
        payload.write(0x08)
        payload.write(0x00)
        // field 2 string = https://cdn1.example/a.m4a
        val url1 = "https://cdn1.example/a.m4a".toByteArray()
        payload.write(0x12)
        payload.write(url1.size)
        payload.write(url1)
        // field 2 string = https://cdn2.example/a.m4a
        val url2 = "https://cdn2.example/a.m4a".toByteArray()
        payload.write(0x12)
        payload.write(url2.size)
        payload.write(url2)
        // field 4 bytes = [0xDE, 0xAD, 0xBE, 0xEF]
        val fid = byteArrayOf(0xDE.toByte(), 0xAD.toByte(), 0xBE.toByte(), 0xEF.toByte())
        payload.write(0x22)
        payload.write(fid.size)
        payload.write(fid)

        val parsed = SpotifyWidevineMediaClient.parseStorageResolveProtobuf(payload.toByteArray())
        assertTrue(parsed.isCdn)
        assertEquals(listOf("https://cdn1.example/a.m4a", "https://cdn2.example/a.m4a"), parsed.cdnUrls)
        assertArrayEquals(fid, parsed.fileId)
    }

    @Test
    fun widevineHlsRewriterNormalizesKeyFormatMapAndSegments() {
        val rawM3u8 =
            """
            #EXTM3U
            #EXT-X-VERSION:7
            #EXT-X-TARGETDURATION:10
            #EXT-X-KEY:METHOD=SAMPLE-AES,URI="data:text/plain;base64,AAAA",KEYFORMAT="com.spotify.widevine"
            #EXT-X-MAP:URI="https://cdn.spotify.example/init.m4a",BYTERANGE="1024@0"
            #EXTINF:9.5,
            #EXT-X-BYTERANGE:65536@1024
            https://cdn.spotify.example/seg1.m4a
            #EXT-X-ENDLIST
            """.trimIndent()

        val audioUri = WidevineMediaUri.audio("cccc3333")
        val rewritten = WidevineHlsRewriter.rewriteForExoPlayer(rawM3u8, audioUri)

        assertTrue(rewritten.contains("""KEYFORMAT="${WidevineHlsRewriter.WIDEVINE_KEYFORMAT_UUID}""""))
        assertFalse(rewritten.contains("com.spotify.widevine"))
        assertTrue(rewritten.contains("""#EXT-X-MAP:URI="$audioUri",BYTERANGE="1024@0""""))
        assertTrue(rewritten.lines().contains(audioUri))
        assertFalse(rewritten.contains("https://cdn.spotify.example"))

        // Also verifies insertion when KEYFORMAT is absent.
        val added = WidevineHlsRewriter.withWidevineKeyFormat("""#EXT-X-KEY:METHOD=SAMPLE-AES,URI="data:base64,AA"""")
        assertTrue(added.endsWith(""",KEYFORMAT="${WidevineHlsRewriter.WIDEVINE_KEYFORMAT_UUID}""""))
    }

    @Test
    fun licenseClientFailsOverAcrossHostsPinsLastGoodAndEnforcesProvisionAllowlist() {
        val store =
            InMemoryWidevineAuthStore(
                WidevineStoredAuth(
                    spDc = sampleSpDc,
                    deviceId = "0123456789abcdef0123456789abcdef01234567",
                    webAccessToken = "web-tok",
                    webAccessTokenExpiryMs = 9_999_999_999_999L,
                    clientToken = "client-tok",
                    clientTokenExpiryMs = 9_999_999_999_999L
                )
            )
        val attemptedHosts = mutableListOf<String>()
        val transport =
            object : WidevineHttpTransport {
                override fun get(url: String, headers: Map<String, String>, timeoutMs: Int): WidevineHttpReply =
                    throw UnsupportedOperationException()

                override fun post(
                    url: String,
                    headers: Map<String, String>,
                    body: ByteArray,
                    timeoutMs: Int
                ): WidevineHttpReply {
                    val host = URL(url).host
                    attemptedHosts += host
                    return when (host) {
                        "h1.spotify.com" -> throw IOException("TLS handshake cut")
                        "h2.spotify.com" -> WidevineHttpReply(429, ByteArray(0))
                        "h3.spotify.com" -> WidevineHttpReply(200, byteArrayOf(7, 8, 9))
                        else -> WidevineHttpReply(500, ByteArray(0))
                    }
                }
            }

        val sessionClient = SpotifyWebSessionClient(store, transport, nowMs = { 1_000L })
        val licenseClient =
            SpotifyWidevineLicenseClient(
                sessionClient = sessionClient,
                transport = transport,
                hosts = listOf("h1.spotify.com", "h2.spotify.com", "h3.spotify.com"),
                nowMs = { 1_000L },
                sleepMs = {}
            )

        val license1 = licenseClient.postLicense(byteArrayOf(1, 2, 3))
        assertArrayEquals(byteArrayOf(7, 8, 9), license1)
        assertEquals(listOf("h1.spotify.com", "h2.spotify.com", "h3.spotify.com"), attemptedHosts)

        // Second call tries lastGoodHost (h3) first.
        attemptedHosts.clear()
        val license2 = licenseClient.postLicense(byteArrayOf(4, 5, 6))
        assertArrayEquals(byteArrayOf(7, 8, 9), license2)
        assertEquals(listOf("h3.spotify.com"), attemptedHosts)

        assertTrue(
            SpotifyWidevineLicenseClient.isAllowedProvisionTarget(
                "https://www.googleapis.com/certificateprovisioning/v1/devicecertificates/create"
            )
        )
        assertFalse(
            SpotifyWidevineLicenseClient.isAllowedProvisionTarget(
                "http://www.googleapis.com/certificateprovisioning/v1/devicecertificates/create"
            )
        )
        assertFalse(
            SpotifyWidevineLicenseClient.isAllowedProvisionTarget("https://evil.example.com/provision")
        )
    }

    @Test
    fun stateMachineGuardsHeadphonesWidevineAbsenceAndStaleGenerations() {
        val backend = FakeWidevineBackend()
        val machine = SpotifyWidevineStateMachine(backend) {}
        val queue =
            listOf(
                WidevineTrackItem("spotify:track:t1", "Song 1", "Artist 1"),
                WidevineTrackItem("spotify:track:t2", "Song 2", "Artist 2")
            )

        // Without headphones -> paused safely.
        backend.safeOutput = false
        val blocked = machine.playQueue(queue, 0)
        assertEquals(WidevinePlaybackPhase.PAUSED, blocked.phase)
        assertEquals(0, backend.startedGenerations.size)

        // Connect headphones, but watch lacks Widevine CDM -> resolves protocol then fails explicitly.
        backend.safeOutput = true
        backend.widevineCdm = false
        val resolving = machine.playQueue(queue, 0)
        assertEquals(WidevinePlaybackPhase.RESOLVING, resolving.phase)
        val gen1 = backend.startedGenerations.last()
        val noCdm = machine.onTrackResolved(gen1, 180_000L, "128kbps MP4 · 2个CDN")
        assertEquals(WidevinePlaybackPhase.ERROR, noCdm.phase)
        assertTrue(noCdm.detail.contains("协议取流成功"))
        assertTrue(noCdm.detail.contains("Widevine CDM"))

        // Enable Widevine CDM -> plays, skips next, ignores stale callback from previous track.
        backend.widevineCdm = true
        machine.playQueue(queue, 0)
        val gen2 = backend.startedGenerations.last()
        assertEquals(WidevinePlaybackPhase.BUFFERING, machine.onTrackResolved(gen2, 180_000L, "128kbps").phase)
        assertEquals(WidevinePlaybackPhase.PLAYING, machine.onPlayerPlaying(gen2, 5_000L, 180_000L).phase)

        // Stale event from gen1 must not corrupt gen2.
        assertEquals(WidevinePlaybackPhase.PLAYING, machine.onPlayerError(gen1, "stale error").phase)

        // Headphone disconnect pauses immediately.
        val disconnected = machine.onOutputDisconnected()
        assertEquals(WidevinePlaybackPhase.PAUSED, disconnected.phase)
        assertTrue(backend.pausedCalled)

        // End of track 1 auto-advances to track 2.
        machine.resume()
        val advanced = machine.onPlayerEnded(gen2)
        assertEquals(WidevinePlaybackPhase.RESOLVING, advanced.phase)
        assertEquals("spotify:track:t2", advanced.trackUri)
    }

    @Test
    fun lanPairingServerEnforcesOneTimeTokenAndAcceptsValidSubmission() {
        var receivedSpDc: String? = null
        val server =
            WidevineLanPairingServer(
                bindAddress = InetAddress.getLoopbackAddress(),
                onCredentialsSubmitted = { spDc, _ ->
                    receivedSpDc = parseSpDcInput(spDc)
                    if (receivedSpDc != null) Result.success("ok") else Result.failure(IllegalArgumentException("bad"))
                }
            )
        server.use { pairing ->
            val endpoint = pairing.start()
            assertEquals("127.0.0.1", endpoint.host)

            // GET without token -> 403.
            val badGet = (URL("http://127.0.0.1:${endpoint.port}/?k=wrong").openConnection() as HttpURLConnection)
            assertEquals(403, badGet.responseCode)
            badGet.disconnect()

            // GET with valid token -> 200 pairing HTML.
            val okGet = (URL(endpoint.url).openConnection() as HttpURLConnection)
            assertEquals(200, okGet.responseCode)
            val html = okGet.inputStream.bufferedReader().readText()
            assertTrue(html.contains("Spotfurry"))
            okGet.disconnect()

            // POST /submit with valid token & sp_dc -> 200 and callback invoked.
            val postConn = (URL("http://127.0.0.1:${endpoint.port}/submit").openConnection() as HttpURLConnection)
            postConn.requestMethod = "POST"
            postConn.doOutput = true
            val form =
                "k=${URLEncoder.encode(endpoint.token, "UTF-8")}" +
                    "&sp_dc=${URLEncoder.encode("sp_dc=$sampleSpDc", "UTF-8")}"
            postConn.outputStream.use { it.write(form.toByteArray(Charsets.UTF_8)) }
            assertEquals(200, postConn.responseCode)
            postConn.disconnect()
            assertEquals(sampleSpDc, receivedSpDc)
        }
    }
}

private class InMemoryWidevineAuthStore(private var value: WidevineStoredAuth? = null) : WidevineAuthStore {
    override fun load(): WidevineStoredAuth? = value
    override fun save(auth: WidevineStoredAuth) {
        value = auth
    }
    override fun clear() {
        value = null
    }
}

private class FakeWidevineBackend : WidevinePlaybackBackend {
    var safeOutput: Boolean = true
    var storedCredentials: Boolean = true
    var widevineCdm: Boolean = true
    var pausedCalled: Boolean = false
    val startedGenerations = mutableListOf<Int>()

    override fun hasSafeOutput(): Boolean = safeOutput
    override fun hasStoredCredentials(): Boolean = storedCredentials
    override fun hasWidevineCdm(): Boolean = widevineCdm
    override fun startTrack(item: WidevineTrackItem, generation: Int) {
        startedGenerations += generation
    }
    override fun pausePlayer() {
        pausedCalled = true
    }
    override fun resumePlayer(): Boolean = safeOutput && widevineCdm
    override fun stopAndRelease() = Unit
    override fun currentPositionMs(): Long = 5_000L
    override fun durationMs(): Long = 180_000L
}

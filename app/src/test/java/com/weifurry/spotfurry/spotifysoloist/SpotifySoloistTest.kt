package com.weifurry.spotfurry.spotifysoloist

import java.io.IOException
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.URL
import java.net.URLEncoder
import java.util.concurrent.CopyOnWriteArrayList
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class SpotifySoloistTest {
    private val sampleToken = "0123456789abcdef0123456789abcdef0123456789abcdef"

    @Test
    fun normalizeSoloistBaseUrlHandlesHttpsLanHttpAndRejectsUnsafeInputs() {
        // HTTPS & omitted scheme
        assertEquals("https://soloist.example.com", normalizeSoloistBaseUrl("soloist.example.com"))
        assertEquals("https://soloist.example.com", normalizeSoloistBaseUrl("  https://Soloist.Example.COM///  "))
        assertEquals("https://soloist.example.com", normalizeSoloistBaseUrl("https://soloist.example.com:443/"))
        assertEquals(
            "https://soloist.example.com:8443/bridge",
            normalizeSoloistBaseUrl("https://soloist.example.com:8443/bridge/")
        )

        // Loopback & RFC1918 LAN HTTP allowed
        assertEquals("http://localhost:8787", normalizeSoloistBaseUrl("http://localhost:8787/"))
        assertEquals("http://127.0.0.1:8787", normalizeSoloistBaseUrl("http://127.0.0.1:8787"))
        assertEquals("http://127.1.2.3", normalizeSoloistBaseUrl("http://127.1.2.3:80/"))
        assertEquals("http://10.0.0.5:8787", normalizeSoloistBaseUrl("http://10.0.0.5:8787"))
        assertEquals("http://192.168.1.42:8787", normalizeSoloistBaseUrl("http://192.168.1.42:8787/"))
        assertEquals("http://172.16.0.1:8787", normalizeSoloistBaseUrl("http://172.16.0.1:8787"))
        assertEquals("http://172.31.255.254:8787", normalizeSoloistBaseUrl("http://172.31.255.254:8787"))

        // Public cleartext HTTP rejected
        assertNull(normalizeSoloistBaseUrl("http://soloist.example.com"))
        assertNull(normalizeSoloistBaseUrl("http://8.8.8.8:8787"))
        assertNull(normalizeSoloistBaseUrl("http://172.15.0.1:8787"))
        assertNull(normalizeSoloistBaseUrl("http://172.32.0.1:8787"))

        // Control chars, spaces, bad schemes, empty host, userinfo, query/fragment rejected
        assertNull(normalizeSoloistBaseUrl(""))
        assertNull(normalizeSoloistBaseUrl("   "))
        assertNull(normalizeSoloistBaseUrl("https://"))
        assertNull(normalizeSoloistBaseUrl("https://bad host.example.com"))
        assertNull(normalizeSoloistBaseUrl("https://bad\nhost.example.com"))
        assertNull(normalizeSoloistBaseUrl("https://bad\u0000host.example.com"))
        assertNull(normalizeSoloistBaseUrl("ftp://soloist.example.com"))
        assertNull(normalizeSoloistBaseUrl("javascript:alert(1)"))
        assertNull(normalizeSoloistBaseUrl("https://user:pass@soloist.example.com"))
        assertNull(normalizeSoloistBaseUrl("https://soloist.example.com?foo=bar"))
        assertNull(normalizeSoloistBaseUrl("https://soloist.example.com#frag"))
        assertNull(normalizeSoloistBaseUrl("http://192.168.999.1:8787"))
        assertNull(normalizeSoloistBaseUrl("https://soloist.example.com:99999"))
        assertNull(normalizeSoloistBaseUrl("https://soloist.example.com:"))
    }

    @Test
    fun parseSoloistQuickInputAcceptsUriAndJsonSnippetsAndRejectsInvalid() {
        val uriSnippet =
            "spotfurry-soloist://pair?url=${URLEncoder.encode("https://music.example.com/", "UTF-8")}" +
                "&token=${URLEncoder.encode(sampleToken, "UTF-8")}"
        assertEquals(
            "https://music.example.com" to sampleToken,
            parseSoloistQuickInput(uriSnippet)
        )

        val jsonSnippet = """{"url":"music.example.com/","token":"$sampleToken"}"""
        assertEquals(
            "https://music.example.com" to sampleToken,
            parseSoloistQuickInput(jsonSnippet)
        )

        val lanJson = """{"base_url":"http://192.168.1.20:8787/","token":"Bearer $sampleToken"}"""
        assertEquals(
            "http://192.168.1.20:8787" to sampleToken,
            parseSoloistQuickInput(lanJson)
        )

        // Invalid quick inputs
        assertNull(parseSoloistQuickInput("not a snippet"))
        assertNull(parseSoloistQuickInput("spotfurry-soloist://pair?url=http%3A%2F%2Fpublic.example.com&token=$sampleToken"))
        assertNull(parseSoloistQuickInput("""{"url":"https://music.example.com","token":"   "}"""))
        assertNull(parseSoloistQuickInput("""{"url":"https://music.example.com","token":"bad token with space"}"""))
    }

    @Test
    fun bridgeClientVerifiesParsesStatusAndExercisesEndpoints() {
        val store = InMemorySoloistConfigStore()
        val calls = mutableListOf<Pair<String, String>>()
        var lastPostBody = ""

        val transport =
            object : SoloistHttpTransport {
                override fun get(url: String, headers: Map<String, String>, timeoutMs: Int): SoloistHttpReply {
                    calls += "GET" to url
                    assertEquals("Bearer $sampleToken", headers["Authorization"])
                    return SoloistHttpReply(200, sampleStatusJson(streamGen = 3).toByteArray())
                }

                override fun post(
                    url: String,
                    headers: Map<String, String>,
                    body: ByteArray,
                    timeoutMs: Int
                ): SoloistHttpReply {
                    calls += "POST" to url
                    assertEquals("Bearer $sampleToken", headers["Authorization"])
                    lastPostBody = body.toString(Charsets.UTF_8)
                    val gen = if (url.endsWith("/api/play") || url.endsWith("/api/next")) 4 else 3
                    return SoloistHttpReply(200, sampleStatusJson(streamGen = gen).toByteArray())
                }
            }

        val client = SoloistBridgeClient(store, transport)

        // Supports one-line quick snippet in baseUrlRaw when tokenRaw is blank.
        val quickSnippet =
            "spotfurry-soloist://pair?url=${URLEncoder.encode("https://cloud.example.com/", "UTF-8")}" +
                "&token=$sampleToken"
        val status = client.verifyAndSaveConfig(quickSnippet, "")

        assertTrue(status.soloistConnected)
        assertFalse(status.soloistExpired)
        assertEquals("0.4.2", status.soloistVersion)
        assertTrue(status.loggedIn)
        assertTrue(status.isActive)
        assertEquals("Spotfurry Cloud", status.deviceName)
        assertEquals("playing", status.playbackStatus)
        assertEquals("lossless", status.audioQualityTier)
        assertEquals(24, status.sourceBitDepth)
        assertEquals("spotify:track:abc1234567890", status.trackUri)
        assertEquals("Test Track", status.trackTitle)
        assertEquals("Test Artist", status.trackArtist)
        assertEquals(210_000L, status.durationMs)
        assertEquals(15_000L, status.positionMs)
        assertEquals(1.0, status.speed, 0.001)
        assertEquals(3, status.streamGen)
        assertEquals(192, status.bitrateKbps)
        assertEquals("mp3", status.streamFormat)
        assertEquals("", status.lastError)

        val saved = store.load()
        assertNotNull(saved)
        assertEquals("https://cloud.example.com", saved!!.baseUrl)
        assertEquals(sampleToken, saved.token)
        assertEquals("Spotfurry Cloud", saved.deviceName)
        assertEquals("https://cloud.example.com/stream?gen=4", client.buildStreamUrl(saved, 4))
        assertFalse(client.buildStreamUrl(saved, 4).contains(sampleToken))

        // Exercise play/pause/resume/next/prev/seek/stop/activate
        val played = client.play("spotify:track:abc1234567890", listOf("spotify:track:next1234567890"))
        assertEquals(4, played.streamGen)
        assertTrue(lastPostBody.contains("spotify:track:abc1234567890"))
        assertTrue(lastPostBody.contains("spotify:track:next1234567890"))

        client.pause()
        client.resume()
        client.skipNext()
        client.skipPrevious()
        client.seek(45_000L)
        assertTrue(lastPostBody.contains("45000"))
        client.stop()
        client.activate()
        client.fetchStatus()

        assertEquals(
            listOf(
                "GET" to "https://cloud.example.com/api/status",
                "POST" to "https://cloud.example.com/api/play",
                "POST" to "https://cloud.example.com/api/pause",
                "POST" to "https://cloud.example.com/api/resume",
                "POST" to "https://cloud.example.com/api/next",
                "POST" to "https://cloud.example.com/api/prev",
                "POST" to "https://cloud.example.com/api/seek",
                "POST" to "https://cloud.example.com/api/stop",
                "POST" to "https://cloud.example.com/api/activate",
                "GET" to "https://cloud.example.com/api/status"
            ),
            calls
        )
    }

    @Test
    fun bridgeClientMaps401And503AndExpiredAndTimeoutErrorsCleanly() {
        val store = InMemorySoloistConfigStore()
        var replyProvider: () -> SoloistHttpReply = { SoloistHttpReply(401, """{"ok":false,"error":"Unauthorized"}""".toByteArray()) }

        val transport =
            object : SoloistHttpTransport {
                override fun get(url: String, headers: Map<String, String>, timeoutMs: Int): SoloistHttpReply =
                    replyProvider()

                override fun post(
                    url: String,
                    headers: Map<String, String>,
                    body: ByteArray,
                    timeoutMs: Int
                ): SoloistHttpReply = replyProvider()
            }

        val client = SoloistBridgeClient(store, transport)

        // 401 -> SoloistUnauthorizedException and config NOT saved; token never leaked
        try {
            client.verifyAndSaveConfig("https://cloud.example.com", sampleToken)
            fail("Expected SoloistUnauthorizedException")
        } catch (e: SoloistUnauthorizedException) {
            assertTrue(e.message.orEmpty().contains("401"))
            assertFalse(e.message.orEmpty().contains(sampleToken))
            assertFalse(store.hasConfig())
        }

        // Save valid config then test 503 unpaired/expired errors from bridge.py
        replyProvider = { SoloistHttpReply(200, sampleStatusJson(loggedIn = false).toByteArray()) }
        val unpairedStatus = client.verifyAndSaveConfig("https://cloud.example.com", sampleToken)
        assertFalse(unpairedStatus.loggedIn)
        assertTrue(store.hasConfig())

        replyProvider = {
            SoloistHttpReply(
                503,
                """{"ok":false,"error":"Soloist 90 天构建已过期，请在服务器执行 ./scripts/update-soloist.sh 更新"}"""
                    .toByteArray()
            )
        }
        try {
            client.play("spotify:track:abc1234567890")
            fail("Expected SoloistBridgeHttpException")
        } catch (e: SoloistBridgeHttpException) {
            assertEquals(503, e.statusCode)
            assertTrue(e.message.orEmpty().contains("90 天构建已过期"))
        }

        replyProvider = {
            SoloistHttpReply(
                503,
                """{"ok":false,"error":"服务器 Soloist 尚未完成首次 Spotify Connect 配对"}""".toByteArray()
            )
        }
        try {
            client.resume()
            fail("Expected SoloistBridgeHttpException")
        } catch (e: SoloistBridgeHttpException) {
            assertEquals(503, e.statusCode)
            assertTrue(e.message.orEmpty().contains("Spotify Connect 配对"))
        }

        // Network timeout maps to user-friendly Chinese IOException
        val timeoutClient =
            SoloistBridgeClient(
                store,
                object : SoloistHttpTransport {
                    override fun get(url: String, headers: Map<String, String>, timeoutMs: Int): SoloistHttpReply =
                        throw SocketTimeoutException("Read timed out")

                    override fun post(
                        url: String,
                        headers: Map<String, String>,
                        body: ByteArray,
                        timeoutMs: Int
                    ): SoloistHttpReply = throw SocketTimeoutException("Read timed out")
                }
            )
        try {
            timeoutClient.fetchStatus()
            fail("Expected IOException")
        } catch (e: java.io.IOException) {
            assertTrue(e.message.orEmpty().contains("超时"))
        }

        // Invalid URL throws IllegalArgumentException
        try {
            client.verifyAndSaveConfig("http://public.example.com", sampleToken)
            fail("Expected IllegalArgumentException")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message.orEmpty().contains("https://"))
        }
    }

    @Test
    fun lanPairingServerEnforcesTokenAndSupportsManualAndQuickInput() {
        val submissions = mutableListOf<Pair<String, String>>()
        val server =
            SoloistLanPairingServer(
                bindAddress = InetAddress.getLoopbackAddress(),
                onConfigSubmitted = { urlRaw, tokenRaw ->
                    submissions += urlRaw to tokenRaw
                    if (urlRaw.contains("fail")) {
                        Result.failure(IllegalArgumentException("模拟校验失败"))
                    } else {
                        Result.success("已连接 Spotfurry Cloud")
                    }
                }
            )
        server.use { pairing ->
            val endpoint = pairing.start()
            assertEquals("127.0.0.1", endpoint.host)
            assertTrue(endpoint.isLoopbackOnly)
            assertEquals(32, endpoint.token.length)

            // GET with invalid token -> 403
            val badGet = URL("http://127.0.0.1:${endpoint.port}/?k=invalid").openConnection() as HttpURLConnection
            assertEquals(403, badGet.responseCode)
            badGet.disconnect()

            // GET with valid token -> 200 HTML form
            val okGet = URL(endpoint.url).openConnection() as HttpURLConnection
            assertEquals(200, okGet.responseCode)
            val html = okGet.inputStream.bufferedReader().readText()
            assertTrue(html.contains("Spotfurry 云端 Soloist 配对"))
            assertTrue(html.contains("name=\"quick_input\""))
            assertTrue(html.contains("name=\"base_url\""))
            assertTrue(html.contains("name=\"token\""))
            okGet.disconnect()

            // POST /submit with wrong token -> 403
            val badPost = URL("http://127.0.0.1:${endpoint.port}/submit").openConnection() as HttpURLConnection
            badPost.requestMethod = "POST"
            badPost.doOutput = true
            badPost.outputStream.use { it.write("k=wrong&base_url=https://a.com&token=tok".toByteArray()) }
            assertEquals(403, badPost.responseCode)
            badPost.disconnect()

            // POST /submit with manual base_url + token -> 200
            val manualPost = URL("http://127.0.0.1:${endpoint.port}/submit").openConnection() as HttpURLConnection
            manualPost.requestMethod = "POST"
            manualPost.doOutput = true
            val manualForm =
                "k=${URLEncoder.encode(endpoint.token, "UTF-8")}" +
                    "&base_url=${URLEncoder.encode("https://cloud.example.com", "UTF-8")}" +
                    "&token=${URLEncoder.encode(sampleToken, "UTF-8")}"
            manualPost.outputStream.use { it.write(manualForm.toByteArray(Charsets.UTF_8)) }
            assertEquals(200, manualPost.responseCode)
            manualPost.disconnect()

            // POST /submit with one-line quick_input -> 200
            val quickSnippet = "spotfurry-soloist://pair?url=https%3A%2F%2Fcloud.example.com&token=$sampleToken"
            val quickPost = URL("http://127.0.0.1:${endpoint.port}/submit").openConnection() as HttpURLConnection
            quickPost.requestMethod = "POST"
            quickPost.doOutput = true
            val quickForm =
                "k=${URLEncoder.encode(endpoint.token, "UTF-8")}" +
                    "&quick_input=${URLEncoder.encode(quickSnippet, "UTF-8")}"
            quickPost.outputStream.use { it.write(quickForm.toByteArray(Charsets.UTF_8)) }
            assertEquals(200, quickPost.responseCode)
            quickPost.disconnect()

            // POST /submit callback failure -> 400
            val failPost = URL("http://127.0.0.1:${endpoint.port}/submit").openConnection() as HttpURLConnection
            failPost.requestMethod = "POST"
            failPost.doOutput = true
            val failForm =
                "k=${URLEncoder.encode(endpoint.token, "UTF-8")}" +
                    "&base_url=https://fail.example.com&token=$sampleToken"
            failPost.outputStream.use { it.write(failForm.toByteArray(Charsets.UTF_8)) }
            assertEquals(400, failPost.responseCode)
            failPost.disconnect()

            assertEquals(
                listOf(
                    "https://cloud.example.com" to sampleToken,
                    quickSnippet to "",
                    "https://fail.example.com" to sampleToken
                ),
                submissions
            )
        }
    }

    @Test
    fun stateMachineHandlesOutputPolicyBtDisconnectStaleGenerationsAndQueue() {
        val backend = FakeSoloistBackend(
            storedConfig = SoloistStoredConfig("https://cloud.example.com", sampleToken, "Spotfurry Cloud")
        )
        var clock = 1_000L
        val machine = SpotifySoloistStateMachine(backend = backend, onStateChanged = {}, nowMs = { clock })
        val queue =
            listOf(
                SoloistTrackItem("spotify:track:t1111111111", "Song 1", "Artist 1"),
                SoloistTrackItem("spotify:track:t2222222222", "Song 2", "Artist 2"),
                SoloistTrackItem("spotify:track:t3333333333", "Song 3", "Artist 3")
            )

        // Headphones-only mode enabled and no headphones -> paused safely, remote play NOT invoked.
        backend.allowedOutput = false
        val blocked = machine.playQueue(queue, 0)
        assertEquals(SoloistPlaybackPhase.PAUSED, blocked.phase)
        assertTrue(blocked.detail.contains("仅蓝牙耳机模式"))
        assertEquals(0, backend.startedPlays.size)

        // Output becomes available (watch speaker or BT headphones) -> resume starts queued track remotely.
        backend.allowedOutput = true
        val resumed = machine.resume()
        assertEquals(SoloistPlaybackPhase.CONNECTING, resumed.phase)
        assertEquals(1, backend.startedPlays.size)
        assertEquals("spotify:track:t1111111111", backend.startedPlays[0].item.uri)
        assertEquals(
            listOf("spotify:track:t2222222222", "spotify:track:t3333333333"),
            backend.startedPlays[0].queueUris
        )

        val gen1 = backend.startedPlays[0].generation
        val buffering =
            machine.onRemotePlayStarted(
                gen1,
                sampleBridgeStatus(
                    trackUri = "spotify:track:t1111111111",
                    title = "Song 1",
                    artist = "Artist 1",
                    durationMs = 200_000L,
                    positionMs = 1_000L,
                    playbackStatus = "playing"
                )
            )
        assertEquals(SoloistPlaybackPhase.BUFFERING, buffering.phase)
        assertEquals("极高音质 · 192k MP3", buffering.audioQuality)

        val playing = machine.onPlayerPlaying(gen1)
        assertEquals(SoloistPlaybackPhase.PLAYING, playing.phase)
        assertTrue(playing.hasNext)
        assertFalse(playing.hasPrevious)

        // Position interpolates smoothly on refreshState()
        clock += 5_000L
        val synced = machine.refreshState()
        assertEquals(6_000L, synced.positionMs)

        // Bluetooth headphone disconnect auto-pauses both ExoPlayer and Soloist and invalidates gen1.
        val disconnected = machine.onOutputDisconnected()
        assertEquals(SoloistPlaybackPhase.PAUSED, disconnected.phase)
        assertEquals(SpotifySoloistStateMachine.OUTPUT_DISCONNECTED_MESSAGE, disconnected.detail)
        assertEquals(1, backend.pauseCount)

        // Stale callbacks from gen1 must NOT corrupt paused state.
        assertEquals(SoloistPlaybackPhase.PAUSED, machine.onPlayerPlaying(gen1).phase)
        assertEquals(SoloistPlaybackPhase.PAUSED, machine.onPlayerError(gen1, "stale err").phase)
        assertEquals(
            SoloistPlaybackPhase.PAUSED,
            machine.onRemoteStatusUpdate(gen1, sampleBridgeStatus(playbackStatus = "idle")).phase
        )

        // Resume reconnects remote stream via resumeRemoteAndPlayer (since track 1 was started remotely).
        val resuming = machine.resume()
        assertEquals(SoloistPlaybackPhase.CONNECTING, resuming.phase)
        assertEquals(1, backend.resumeGenerations.size)
        val genResume = backend.resumeGenerations.last()
        machine.onRemotePlayStarted(
            genResume,
            sampleBridgeStatus(trackUri = "spotify:track:t1111111111", positionMs = 6_000L, playbackStatus = "playing")
        )
        assertEquals(SoloistPlaybackPhase.PLAYING, machine.onPlayerPlaying(genResume).phase)

        // Skip next & skip previous navigate queue cleanly.
        val skippedNext = machine.skipNext()
        assertEquals(SoloistPlaybackPhase.CONNECTING, skippedNext.phase)
        assertEquals("spotify:track:t2222222222", skippedNext.trackUri)
        assertEquals(1, skippedNext.queueIndex)
        assertTrue(skippedNext.hasPrevious)
        assertTrue(skippedNext.hasNext)

        val genNext = backend.startedPlays.last().generation
        // Stale error from genResume cannot corrupt genNext.
        assertEquals(SoloistPlaybackPhase.CONNECTING, machine.onRemoteCommandFailed(genResume, "old").phase)

        val skippedPrev = machine.skipPrevious()
        assertEquals("spotify:track:t1111111111", skippedPrev.trackUri)
        assertEquals(0, skippedPrev.queueIndex)

        // Remote track end advances queue automatically, and at last track enters ENDED.
        machine.skipNext() // index 1
        machine.skipNext() // index 2 (last)
        val genLast = backend.startedPlays.last().generation
        machine.onRemotePlayStarted(
            genLast,
            sampleBridgeStatus(
                trackUri = "spotify:track:t3333333333",
                title = "Song 3",
                artist = "Artist 3",
                durationMs = 180_000L,
                positionMs = 179_000L,
                playbackStatus = "playing"
            )
        )
        machine.onPlayerPlaying(genLast)
        val ended =
            machine.onRemoteStatusUpdate(
                genLast,
                sampleBridgeStatus(
                    trackUri = "spotify:track:t3333333333",
                    durationMs = 180_000L,
                    positionMs = 180_000L,
                    playbackStatus = "idle"
                )
            )
        assertEquals(SoloistPlaybackPhase.ENDED, ended.phase)
        assertEquals(180_000L, ended.positionMs)
        assertTrue(backend.stopPlayerOnlyCount >= 1)

        // Probe reports expired build explicitly, then healthy server status.
        machine.probeStatus()
        assertEquals(1, backend.probeCount)
        val expired = machine.onProbeSucceeded(sampleBridgeStatus(soloistExpired = true))
        assertEquals(SoloistPlaybackPhase.ERROR, expired.phase)
        assertTrue(expired.detail.contains("90 天构建已过期"))

        val healthy = machine.onProbeSucceeded(sampleBridgeStatus(deviceName = "RackNerd Soloist"))
        assertEquals(SoloistPlaybackPhase.IDLE, healthy.phase)
        assertEquals("RackNerd Soloist", healthy.deviceName)
        assertTrue(healthy.detail.contains("服务器在线"))

        // Clear config resets state and calls stopRemoteAndRelease.
        backend.storedConfig = null
        val cleared = machine.clearConfig()
        assertFalse(cleared.paired)
        assertEquals(SoloistPlaybackPhase.IDLE, cleared.phase)
        assertEquals("", cleared.trackUri)
        assertEquals(1, backend.stopRemoteCount)

        // Re-pairing and refreshing updates paired status and replaces stale clearConfig detail.
        backend.storedConfig = SoloistStoredConfig("https://new.example.com", sampleToken, "New Cloud")
        val repaired = machine.refreshState()
        assertTrue(repaired.paired)
        assertEquals("https://new.example.com", repaired.serverUrl)
        assertEquals("New Cloud", repaired.deviceName)
        assertTrue(repaired.detail.contains("New Cloud"))
    }

    @Test
    fun stateMachineAutoAdvancesOnRemoteIdleAndSnapshotHelpersAreAccurate() {
        val backend = FakeSoloistBackend(
            storedConfig = SoloistStoredConfig("https://cloud.example.com", sampleToken, "Spotfurry Cloud")
        )
        val machine = SpotifySoloistStateMachine(backend = backend, onStateChanged = {})
        val queue =
            listOf(
                SoloistTrackItem("spotify:track:t1111111111", "Song 1", "Artist 1"),
                SoloistTrackItem("spotify:track:t2222222222", "Song 2", "Artist 2")
            )

        machine.playQueue(queue, 0)
        val gen1 = backend.startedPlays.last().generation
        machine.onRemotePlayStarted(
            gen1,
            sampleBridgeStatus(trackUri = "spotify:track:t1111111111", playbackStatus = "playing")
        )
        machine.onPlayerPlaying(gen1)

        // Track 1 ends remotely -> auto-advances to Track 2.
        val advanced =
            machine.onRemoteStatusUpdate(
                gen1,
                sampleBridgeStatus(trackUri = "spotify:track:t1111111111", playbackStatus = "idle")
            )
        assertEquals(SoloistPlaybackPhase.CONNECTING, advanced.phase)
        assertEquals("spotify:track:t2222222222", advanced.trackUri)
        assertEquals(1, advanced.queueIndex)
        assertEquals(2, backend.startedPlays.size)

        // Audio quality formatting covers lossless, tiers, and AAC.
        val lossless =
            sampleBridgeStatus().copy(
                audioQualityTier = "lossless",
                sourceBitDepth = 24,
                bitrateKbps = 256,
                streamFormat = "aac"
            )
        assertEquals("无损 24bit · 256k AAC", formatSoloistAudioQuality(lossless))
        assertEquals(
            "高音质 · 192k MP3",
            formatSoloistAudioQuality(sampleBridgeStatus().copy(audioQualityTier = "high"))
        )

        // Snapshot computed properties across phases.
        assertTrue(SoloistPlaybackSnapshot(phase = SoloistPlaybackPhase.CONNECTING).active)
        assertTrue(SoloistPlaybackSnapshot(phase = SoloistPlaybackPhase.BUFFERING).active)
        assertTrue(SoloistPlaybackSnapshot(phase = SoloistPlaybackPhase.PLAYING).active)
        assertTrue(SoloistPlaybackSnapshot(phase = SoloistPlaybackPhase.PAUSED).active)
        assertFalse(SoloistPlaybackSnapshot(phase = SoloistPlaybackPhase.IDLE).active)
        assertFalse(SoloistPlaybackSnapshot(phase = SoloistPlaybackPhase.ENDED).active)
        assertFalse(SoloistPlaybackSnapshot(phase = SoloistPlaybackPhase.ERROR).active)

        // Unpaired bridge client refuses fetchStatus before configuration.
        val emptyClient =
            SoloistBridgeClient(
                InMemorySoloistConfigStore(),
                object : SoloistHttpTransport {
                    override fun get(url: String, headers: Map<String, String>, timeoutMs: Int): SoloistHttpReply =
                        fail("Should not make HTTP request when unpaired").let { SoloistHttpReply(500, ByteArray(0)) }

                    override fun post(
                        url: String,
                        headers: Map<String, String>,
                        body: ByteArray,
                        timeoutMs: Int
                    ): SoloistHttpReply =
                        fail("Should not make HTTP request when unpaired").let { SoloistHttpReply(500, ByteArray(0)) }
                }
            )
        try {
            emptyClient.fetchStatus()
            fail("Expected IllegalStateException")
        } catch (e: IllegalStateException) {
            assertTrue(e.message.orEmpty().contains("尚未配置"))
        }
    }

    @Test
    fun bridgeClientParsesZeroConfFieldsAndProxiesGetPostAnd409() {
        val store =
            InMemorySoloistConfigStore(
                SoloistStoredConfig("https://cloud.example.com", sampleToken, "Spotfurry Cloud")
            )
        val recordedCalls = mutableListOf<RecordedHttpCall>()
        var nextReply: SoloistHttpReply =
            SoloistHttpReply(200, sampleStatusJson(loggedIn = false).toByteArray(Charsets.UTF_8))

        val transport =
            object : SoloistHttpTransport {
                override fun get(url: String, headers: Map<String, String>, timeoutMs: Int): SoloistHttpReply {
                    recordedCalls += RecordedHttpCall("GET", url, headers, null)
                    return nextReply
                }

                override fun post(
                    url: String,
                    headers: Map<String, String>,
                    body: ByteArray,
                    timeoutMs: Int
                ): SoloistHttpReply {
                    recordedCalls += RecordedHttpCall("POST", url, headers, body.copyOf())
                    return nextReply
                }
            }

        val client = SoloistBridgeClient(store, transport)

        // Older server omitting zc_available / zc_device_name stays compatible with defaults.
        val legacyStatus = client.fetchStatus()
        assertFalse(legacyStatus.zcAvailable)
        assertEquals("", legacyStatus.zcDeviceName)

        // Updated server returning zc_available & zc_device_name parses cleanly.
        nextReply =
            SoloistHttpReply(
                status = 200,
                body =
                    sampleStatusJson(
                        loggedIn = false,
                        zcAvailable = true,
                        zcDeviceName = "RackNerd Spotfurry"
                    ).toByteArray(Charsets.UTF_8)
            )
        val zcStatus = client.fetchStatus()
        assertFalse(zcStatus.loggedIn)
        assertTrue(zcStatus.zcAvailable)
        assertEquals("RackNerd Spotfurry", zcStatus.zcDeviceName)

        // GET /api/zc?action=getInfo preserves status, content-type, and raw JSON bytes.
        val getInfoJson = """{"status":101,"statusString":"OK","remoteName":"RackNerd Spotfurry"}"""
        nextReply =
            SoloistHttpReply(
                status = 200,
                body = getInfoJson.toByteArray(Charsets.UTF_8),
                headers = mapOf("content-type" to "application/json; charset=utf-8")
            )
        val getReply = client.proxyZeroConf("GET", "action=getInfo", null, null)
        assertEquals(200, getReply.status)
        assertEquals("application/json; charset=utf-8", getReply.contentType)
        assertEquals(getInfoJson, getReply.body.toString(Charsets.UTF_8))
        val getCall = recordedCalls.last()
        assertEquals("GET", getCall.method)
        assertEquals("https://cloud.example.com/api/zc?action=getInfo", getCall.url)
        assertEquals("Bearer $sampleToken", getCall.headers["Authorization"])

        // POST /api/zc forwards Content-Type, Bearer auth, and raw body bytes.
        val postPayload = "action=addUser&userName=alice&blob=ENC_BLOB&clientKey=PUB_KEY".toByteArray(Charsets.UTF_8)
        val addUserJson = """{"status":101,"statusString":"OK"}"""
        nextReply =
            SoloistHttpReply(
                status = 200,
                body = addUserJson.toByteArray(Charsets.UTF_8),
                headers = mapOf("Content-Type" to "application/json")
            )
        val postReply =
            client.proxyZeroConf(
                method = "POST",
                rawQuery = "",
                contentType = "application/x-www-form-urlencoded",
                body = postPayload
            )
        assertEquals(200, postReply.status)
        assertEquals("application/json", postReply.contentType)
        assertEquals(addUserJson, postReply.body.toString(Charsets.UTF_8))
        val postCall = recordedCalls.last()
        assertEquals("POST", postCall.method)
        assertEquals("https://cloud.example.com/api/zc", postCall.url)
        assertEquals("Bearer $sampleToken", postCall.headers["Authorization"])
        assertEquals("application/x-www-form-urlencoded", postCall.headers["Content-Type"])
        assertArrayEquals(postPayload, postCall.body)

        // 409 Conflict (already logged in) is returned verbatim without throwing.
        val conflictJson = """{"ok":false,"error":"Soloist 已完成配对，临时配对通道已自动关闭"}"""
        nextReply =
            SoloistHttpReply(
                status = 409,
                body = conflictJson.toByteArray(Charsets.UTF_8),
                headers = mapOf("content-type" to "application/json")
            )
        val conflictReply = client.proxyZeroConf("POST", "", "application/x-www-form-urlencoded", postPayload)
        assertEquals(409, conflictReply.status)
        assertEquals(conflictJson, conflictReply.body.toString(Charsets.UTF_8))

        // Unpaired client throws IllegalStateException before hitting transport.
        val unpairedClient = SoloistBridgeClient(InMemorySoloistConfigStore(), transport)
        try {
            unpairedClient.proxyZeroConf("GET", "action=getInfo", null, null)
            fail("Expected IllegalStateException when unpaired")
        } catch (e: IllegalStateException) {
            assertTrue(e.message.orEmpty().contains("尚未配置"))
        }

        // Network error throws IOException without leaking token or POST payload.
        val timeoutClient =
            SoloistBridgeClient(
                store,
                object : SoloistHttpTransport {
                    override fun get(url: String, headers: Map<String, String>, timeoutMs: Int): SoloistHttpReply =
                        throw SocketTimeoutException("timeout")

                    override fun post(
                        url: String,
                        headers: Map<String, String>,
                        body: ByteArray,
                        timeoutMs: Int
                    ): SoloistHttpReply = throw SocketTimeoutException("timeout")
                }
            )
        try {
            timeoutClient.proxyZeroConf("POST", "", "application/x-www-form-urlencoded", postPayload)
            fail("Expected IOException on timeout")
        } catch (e: IOException) {
            assertTrue(e.message.orEmpty().contains("超时"))
            assertFalse(e.message.orEmpty().contains(sampleToken))
            assertFalse(e.message.orEmpty().contains("ENC_BLOB"))
        }
    }

    @Test
    fun connectRelayServerForwardsGetAndPostContentLengthAndChunkedAndCleansUp() {
        val forwarded = CopyOnWriteArrayList<RecordedZeroConfForward>()
        val activities = CopyOnWriteArrayList<String>()
        var replyStatus = 200
        var replyJson = """{"status":101,"statusString":"OK","remoteName":"RackNerd Cloud"}"""

        val registrar = FakeZeroConfNsdRegistrar()
        val server =
            SoloistConnectRelayServer(
                serviceName = "RackNerd Cloud",
                forwarder = { method, rawQuery, contentType, body ->
                    forwarded += RecordedZeroConfForward(method, rawQuery, contentType, body?.copyOf())
                    SoloistRawHttpReply(
                        status = replyStatus,
                        contentType = "application/json; charset=utf-8",
                        body = replyJson.toByteArray(Charsets.UTF_8)
                    )
                },
                bindAddress = InetAddress.getLoopbackAddress(),
                nsdRegistrar = registrar,
                onActivity = { msg -> activities += msg }
            )

        val endpoint = server.start()
        try {
            assertEquals("127.0.0.1", endpoint.host)
            assertTrue(endpoint.isLoopbackOnly)
            assertTrue(endpoint.port > 0)
            assertEquals("RackNerd Cloud", endpoint.serviceName)
            assertEquals(listOf("RackNerd Cloud" to endpoint.port), registrar.registeredCalls)
            assertEquals(0, registrar.unregisterCount)

            // 1. GET /zc?action=getInfo
            val getConn =
                URL("http://127.0.0.1:${endpoint.port}/zc?action=getInfo").openConnection() as HttpURLConnection
            assertEquals(200, getConn.responseCode)
            assertEquals("application/json; charset=utf-8", getConn.contentType)
            val getResp = getConn.inputStream.bufferedReader(Charsets.UTF_8).readText()
            getConn.disconnect()
            assertEquals(replyJson, getResp)
            assertEquals(1, forwarded.size)
            assertEquals("GET", forwarded[0].method)
            assertEquals("action=getInfo", forwarded[0].rawQuery)
            assertNull(forwarded[0].body)
            assertTrue(activities.any { it.contains("getInfo") })

            // 2. POST /zc with Content-Length (ensuring secrets are never emitted to onActivity)
            replyJson = """{"status":101,"statusString":"OK"}"""
            val secretForm =
                "action=addUser&userName=secret_user&blob=SUPER_SECRET_BLOB&clientKey=SUPER_SECRET_KEY"
            val postConn =
                URL("http://127.0.0.1:${endpoint.port}/zc").openConnection() as HttpURLConnection
            postConn.requestMethod = "POST"
            postConn.doOutput = true
            postConn.setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
            postConn.outputStream.use { it.write(secretForm.toByteArray(Charsets.UTF_8)) }
            assertEquals(200, postConn.responseCode)
            val postResp = postConn.inputStream.bufferedReader(Charsets.UTF_8).readText()
            postConn.disconnect()
            assertEquals(replyJson, postResp)
            assertEquals(2, forwarded.size)
            assertEquals("POST", forwarded[1].method)
            assertEquals("", forwarded[1].rawQuery)
            assertEquals("application/x-www-form-urlencoded", forwarded[1].contentType)
            assertEquals(secretForm, forwarded[1].body?.toString(Charsets.UTF_8))
            assertTrue(activities.any { it.contains("addUser") })
            assertTrue(activities.none { it.contains("SUPER_SECRET_BLOB") || it.contains("SUPER_SECRET_KEY") || it.contains("secret_user") })

            // 3. POST /zc with Transfer-Encoding: chunked (multi-chunk + chunk extension)
            val chunk1 = "action=addUser&userName=chunked_u"
            val chunk2 = "&blob=CHUNKED_BLOB_123&clientKey=CHUNKED_KEY_456"
            val rawChunkedReq =
                buildString {
                    append("POST /zc HTTP/1.1\r\n")
                    append("Host: 127.0.0.1:${endpoint.port}\r\n")
                    append("Content-Type: application/x-www-form-urlencoded\r\n")
                    append("Transfer-Encoding: chunked\r\n")
                    append("\r\n")
                    append(chunk1.toByteArray(Charsets.UTF_8).size.toString(16)).append(";ext=1\r\n")
                    append(chunk1).append("\r\n")
                    append(chunk2.toByteArray(Charsets.UTF_8).size.toString(16)).append("\r\n")
                    append(chunk2).append("\r\n")
                    append("0\r\n\r\n")
                }
            val chunkedResponse = sendRawTcpRequest(endpoint.port, rawChunkedReq)
            assertTrue(chunkedResponse.startsWith("HTTP/1.1 200 OK\r\n"))
            assertTrue(chunkedResponse.endsWith("\r\n\r\n$replyJson"))
            assertEquals(3, forwarded.size)
            assertEquals("POST", forwarded[2].method)
            assertEquals(chunk1 + chunk2, forwarded[2].body?.toString(Charsets.UTF_8))
            assertTrue(activities.none { it.contains("CHUNKED_BLOB_123") || it.contains("CHUNKED_KEY_456") })

            // 4. 409 Conflict from forwarder is preserved verbatim.
            replyStatus = 409
            replyJson = """{"ok":false,"error":"already_logged_in"}"""
            val conflictConn =
                URL("http://127.0.0.1:${endpoint.port}/zc").openConnection() as HttpURLConnection
            conflictConn.requestMethod = "POST"
            conflictConn.doOutput = true
            conflictConn.setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
            conflictConn.outputStream.use { it.write("action=addUser".toByteArray(Charsets.UTF_8)) }
            assertEquals(409, conflictConn.responseCode)
            val conflictBody = conflictConn.errorStream.bufferedReader(Charsets.UTF_8).readText()
            conflictConn.disconnect()
            assertEquals(replyJson, conflictBody)
            assertEquals(4, forwarded.size)

            // 5. Oversized >64 KiB Content-Length body -> 413 without calling forwarder.
            val oversizedLengthReq =
                "POST /zc HTTP/1.1\r\n" +
                    "Host: 127.0.0.1:${endpoint.port}\r\n" +
                    "Content-Length: ${SoloistConnectRelayServer.MAX_BODY_BYTES + 1}\r\n\r\n"
            val oversizedLengthResp = sendRawTcpRequest(endpoint.port, oversizedLengthReq)
            assertTrue(oversizedLengthResp.startsWith("HTTP/1.1 413 Payload Too Large\r\n"))
            assertEquals(4, forwarded.size)

            // 6. Oversized >64 KiB chunked body -> 413 without calling forwarder.
            val oversizedChunkHex = (SoloistConnectRelayServer.MAX_BODY_BYTES + 1).toString(16)
            val oversizedChunkedReq =
                "POST /zc HTTP/1.1\r\n" +
                    "Host: 127.0.0.1:${endpoint.port}\r\n" +
                    "Transfer-Encoding: chunked\r\n\r\n" +
                    "$oversizedChunkHex\r\n"
            val oversizedChunkedResp = sendRawTcpRequest(endpoint.port, oversizedChunkedReq)
            assertTrue(oversizedChunkedResp.startsWith("HTTP/1.1 413 Payload Too Large\r\n"))
            assertEquals(4, forwarded.size)

            // 6b. Multi-chunk Int.MAX_VALUE (0x7fffffff) overflow attempt -> 413 without calling forwarder.
            val overflowChunkedReq =
                "POST /zc HTTP/1.1\r\n" +
                    "Host: 127.0.0.1:${endpoint.port}\r\n" +
                    "Transfer-Encoding: chunked\r\n\r\n" +
                    "1\r\na\r\n7fffffff\r\n"
            val overflowChunkedResp = sendRawTcpRequest(endpoint.port, overflowChunkedReq)
            assertTrue(overflowChunkedResp.startsWith("HTTP/1.1 413 Payload Too Large\r\n"))
            assertEquals(4, forwarded.size)

            // 7. Unknown path -> 404 without calling forwarder.
            val notFoundConn =
                URL("http://127.0.0.1:${endpoint.port}/other").openConnection() as HttpURLConnection
            assertEquals(404, notFoundConn.responseCode)
            notFoundConn.disconnect()
            assertEquals(4, forwarded.size)
        } finally {
            // close() wakes accept(); the JVM can defer the last native close until it returns.
            // Wait for actual termination before the existing connection-refusal check.
            assertTrue("Relay listener did not exit", server.closeAndAwaitListener(2_000L))
            // Calling close() again must be idempotent.
            server.close()
        }

        assertEquals(1, registrar.unregisterCount)
        try {
            Socket("127.0.0.1", endpoint.port).use {
                fail("Expected closed relay socket to refuse connections")
            }
        } catch (_: IOException) {
            // Expected once ServerSocket is closed.
        }
    }

    @Test
    fun zeroConfServiceNameSanitizationHandlesBlanksControlCharsAndUtf8Limit() {
        assertEquals(
            SoloistConnectRelayServer.DEFAULT_SERVICE_NAME,
            SoloistConnectRelayServer.sanitizeZeroConfServiceName("")
        )
        assertEquals(
            SoloistConnectRelayServer.DEFAULT_SERVICE_NAME,
            SoloistConnectRelayServer.sanitizeZeroConfServiceName("  \r\n\t ")
        )
        assertEquals(
            "RackNerd Cloud",
            SoloistConnectRelayServer.sanitizeZeroConfServiceName("  RackNerd\n Cloud\u0000 ")
        )
        val longChinese = "云端无损音质播放器".repeat(10)
        val truncated = SoloistConnectRelayServer.sanitizeZeroConfServiceName(longChinese)
        assertTrue(truncated.isNotEmpty())
        assertTrue(truncated.toByteArray(Charsets.UTF_8).size <= 63)
        assertEquals(truncated, String(truncated.toByteArray(Charsets.UTF_8), Charsets.UTF_8))
    }

    private fun sendRawTcpRequest(port: Int, rawRequest: String): String =
        Socket("127.0.0.1", port).use { socket ->
            socket.soTimeout = 5_000
            socket.getOutputStream().apply {
                write(rawRequest.toByteArray(Charsets.ISO_8859_1))
                flush()
            }
            socket.getInputStream().readBytes().toString(Charsets.UTF_8)
        }

    private fun sampleStatusJson(
        streamGen: Int = 1,
        loggedIn: Boolean = true,
        zcAvailable: Boolean? = null,
        zcDeviceName: String? = null
    ): String {
        val zcExtra =
            buildString {
                if (zcAvailable != null) {
                    append(",\n          \"zc_available\": $zcAvailable")
                }
                if (zcDeviceName != null) {
                    append(",\n          \"zc_device_name\": \"$zcDeviceName\"")
                }
            }
        return """
        {
          "ok": true,
          "soloist_connected": true,
          "soloist_expired": false,
          "soloist_version": "0.4.2",
          "logged_in": $loggedIn,
          "is_active": true,
          "device_name": "Spotfurry Cloud",
          "playback_status": "playing",
          "audio_quality": {
            "tier": "lossless",
            "source_bit_depth": 24
          },
          "track": {
            "uri": "spotify:track:abc1234567890",
            "title": "Test Track",
            "artist": "Test Artist",
            "duration_ms": 210000
          },
          "position_ms": 15000,
          "speed": 1.0,
          "stream_gen": $streamGen,
          "bitrate_kbps": 192,
          "stream_format": "mp3",
          "last_error": ""$zcExtra
        }
        """.trimIndent()
    }

    private fun sampleBridgeStatus(
        soloistConnected: Boolean = true,
        soloistExpired: Boolean = false,
        loggedIn: Boolean = true,
        deviceName: String = "Spotfurry Cloud",
        playbackStatus: String = "playing",
        trackUri: String = "spotify:track:t1111111111",
        title: String = "Song 1",
        artist: String = "Artist 1",
        durationMs: Long = 200_000L,
        positionMs: Long = 10_000L
    ): SoloistBridgeStatus =
        SoloistBridgeStatus(
            soloistConnected = soloistConnected,
            soloistExpired = soloistExpired,
            soloistVersion = "0.4.2",
            loggedIn = loggedIn,
            isActive = true,
            deviceName = deviceName,
            playbackStatus = playbackStatus,
            audioQualityTier = "very_high",
            sourceBitDepth = 16,
            trackUri = trackUri,
            trackTitle = title,
            trackArtist = artist,
            durationMs = durationMs,
            positionMs = positionMs,
            speed = if (playbackStatus == "playing") 1.0 else 0.0,
            streamGen = 2,
            bitrateKbps = 192,
            streamFormat = "mp3",
            lastError = ""
        )
}

private class InMemorySoloistConfigStore(
    private var stored: SoloistStoredConfig? = null
) : SoloistConfigStore {
    override fun load(): SoloistStoredConfig? = stored
    override fun save(config: SoloistStoredConfig) {
        stored = config
    }
    override fun clear() {
        stored = null
    }
}

private data class RecordedPlayCall(
    val item: SoloistTrackItem,
    val queueUris: List<String>,
    val generation: Int
)

private class FakeSoloistBackend(
    var storedConfig: SoloistStoredConfig? = null
) : SoloistPlaybackBackend {
    var allowedOutput: Boolean = true
    var pauseCount: Int = 0
    var stopPlayerOnlyCount: Int = 0
    var stopRemoteCount: Int = 0
    var probeCount: Int = 0
    val startedPlays = mutableListOf<RecordedPlayCall>()
    val resumeGenerations = mutableListOf<Int>()

    override fun hasAllowedOutput(): Boolean = allowedOutput
    override fun loadStoredConfig(): SoloistStoredConfig? = storedConfig
    override fun startRemotePlay(item: SoloistTrackItem, queueUris: List<String>, generation: Int) {
        startedPlays += RecordedPlayCall(item, queueUris, generation)
    }
    override fun pauseRemoteAndPlayer(generation: Int) {
        pauseCount += 1
    }
    override fun resumeRemoteAndPlayer(generation: Int) {
        resumeGenerations += generation
    }
    override fun stopPlayerOnly() {
        stopPlayerOnlyCount += 1
    }
    override fun stopRemoteAndRelease() {
        stopRemoteCount += 1
    }
    override fun probeRemoteStatus(generation: Int) {
        probeCount += 1
    }
}

private class RecordedHttpCall(
    val method: String,
    val url: String,
    val headers: Map<String, String>,
    val body: ByteArray?
)

private class RecordedZeroConfForward(
    val method: String,
    val rawQuery: String,
    val contentType: String?,
    val body: ByteArray?
)

private class FakeZeroConfNsdRegistrar : ZeroConfNsdRegistrar {
    val registeredCalls = mutableListOf<Pair<String, Int>>()
    var unregisterCount: Int = 0

    override fun register(serviceName: String, port: Int, onResult: (Result<String>) -> Unit) {
        registeredCalls += serviceName to port
        onResult(Result.success(serviceName))
    }

    override fun unregister() {
        unregisterCount += 1
    }
}

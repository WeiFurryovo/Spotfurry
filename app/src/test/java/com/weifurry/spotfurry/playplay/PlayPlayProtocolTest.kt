package com.weifurry.spotfurry.playplay

import androidx.media3.common.C
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.asResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.buffer
import okio.source
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PlayPlayProtocolTest {
    @Test
    fun encodesAndParsesPlayPlayKeyExchange() {
        val req = PlayPlayProto.encodePlayPlayRequest(
            version = PlayPlayConstants.PLAYPLAY_VERSION,
            token = PlayPlayConstants.PLAYPLAY_TOKEN,
            timestampSeconds = 1_735_000_000L
        )
        val fields = PlayPlayProto.parseFields(req)
        assertEquals(5, fields.size)
        assertEquals(1 to PbVal.Varint(5L), fields[0])
        val tokenField = fields[1].second as PbVal.Bytes
        assertArrayEquals(PlayPlayConstants.PLAYPLAY_TOKEN, tokenField.value)
        assertEquals(4 to PbVal.Varint(1L), fields[2])
        assertEquals(5 to PbVal.Varint(1L), fields[3])
        assertEquals(6 to PbVal.Varint(1_735_000_000L), fields[4])

        val expectedObf = ByteArray(16) { (it + 1).toByte() }
        val resp = ByteArrayOutputStream().apply {
            PlayPlayProto.encodeBytesField(1, expectedObf, this)
        }.toByteArray()
        assertArrayEquals(expectedObf, PlayPlayProto.parsePlayPlayResponse(resp))
    }

    @Test
    fun extractsPreferredOggVorbisFileIdFromExtendedMetadata() {
        val file96 = ByteArray(20) { 0x11 }
        val file160 = ByteArray(20) { 0x22 }
        val file320 = ByteArray(20) { 0x33 }
        val coverHash = ByteArray(20) { 0x44 }.also {
            it[0] = 0xAB.toByte()
            it[1] = 0x67.toByte()
            it[2] = 0x61.toByte()
            it[3] = 0x6D.toByte()
        }

        fun audioFileMsg(id: ByteArray, format: Long): ByteArray = ByteArrayOutputStream().apply {
            PlayPlayProto.encodeBytesField(1, id, this)
            // Spotify metadata.proto is proto2: Format.OGG_VORBIS_96 (0) is explicitly present on the wire.
            PlayPlayProto.encodeVarint((2L shl 3) or 0L, this)
            PlayPlayProto.encodeVarint(format, this)
        }.toByteArray()

        val trackMsg = ByteArrayOutputStream().apply {
            PlayPlayProto.encodeBytesField(3, audioFileMsg(coverHash, 1L), this)
            PlayPlayProto.encodeBytesField(3, audioFileMsg(file96, 0L), this)
            PlayPlayProto.encodeBytesField(3, audioFileMsg(file320, 2L), this)
            PlayPlayProto.encodeBytesField(3, audioFileMsg(file160, 1L), this)
        }.toByteArray()

        val wrapper = ByteArrayOutputStream().apply {
            PlayPlayProto.encodeBytesField(2, trackMsg, this)
        }.toByteArray()

        // Must prefer OGG_VORBIS_160 (format=1) over 320 (2) and 96 (0), and ignore cover hashes
        assertEquals("22".repeat(20), PlayPlayProto.extractOggFileIdFromMetadata(wrapper))
        assertEquals("11".repeat(20), PlayPlayProto.extractOggFileIdFromMetadata(wrapper, PlayPlayQuality.LOW_96.formatOrder))
        assertEquals("33".repeat(20), PlayPlayProto.extractOggFileIdFromMetadata(wrapper, PlayPlayQuality.HIGH_320.formatOrder))
    }

    @Test
    fun parsesReplayGainHeaderAndComputesClampedVolumeFactor() {
        fun makeNormBytes(trackGain: Float, trackPeak: Float, albumGain: Float = 0f, albumPeak: Float = 1f): ByteArray =
            ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN)
                .putFloat(trackGain).putFloat(trackPeak).putFloat(albumGain).putFloat(albumPeak)
                .array()

        val n1 = requireNotNull(PlayPlayNormalization.parse(makeNormBytes(-6.0206f, 0.9f)))
        assertEquals(-6.0206f, n1.trackGainDb, 1e-4f)
        assertEquals(0.9f, n1.trackPeak, 1e-4f)
        assertEquals(0.5f, n1.volumeFactor(), 1e-3f)

        // Positive gain never boosts above 1.0
        val n2 = requireNotNull(PlayPlayNormalization.parse(makeNormBytes(4.0f, 0.5f)))
        assertEquals(1.0f, n2.volumeFactor(), 1e-6f)

        // Peak limiting prevents clipping when gain * peak > 1.0
        val n3 = requireNotNull(PlayPlayNormalization.parse(makeNormBytes(-1.0f, 1.6f)))
        assertEquals(1.0f / 1.6f, n3.volumeFactor(), 1e-5f)

        // Reject corrupt / out-of-range / short buffers
        assertNull(PlayPlayNormalization.parse(ByteArray(8)))
        assertNull(PlayPlayNormalization.parse(makeNormBytes(Float.NaN, 1.0f)))
        assertNull(PlayPlayNormalization.parse(makeNormBytes(-80.0f, 1.0f)))
        assertNull(PlayPlayNormalization.parse(makeNormBytes(-3.0f, 0.0f)))
        assertNull(PlayPlayNormalization.parse(makeNormBytes(-3.0f, 12.0f)))
    }

    @Test
    fun parsesAllHttpsStorageCdnMirrorsInOrderWithoutDuplicates() {
        val json = """{"cdnurl":["http://insecure.example/1","https://cdn1.example/a","https://cdn2.example/b","https://cdn1.example/a",""]}"""
        val urls = PlayPlayDesktopClient.parseStorageCdnUrls(json)
        assertEquals(listOf("https://cdn1.example/a", "https://cdn2.example/b"), urls)
    }

    @Test
    fun oggDataSourceExtractsReplayGainFromPrivateHeaderAndFailsOverAcrossCdnMirrors() {
        val key = ByteArray(16) { (0x55 + it).toByte() }
        val payload = PlayPlayConstants.OGG_MAGIC + "hello-wear-ogg-stream-payload-0123456789".encodeToByteArray()
        val fullPlain = ByteArray(PlayPlayConstants.OGG_HEADER_SIZE + payload.size)
        // Embed ReplayGain (-6.0206 dB, peak 0.9) at Spotify private header offset 144.
        ByteBuffer.wrap(fullPlain, PlayPlayNormalization.HEADER_OFFSET, 16)
            .order(ByteOrder.LITTLE_ENDIAN)
            .putFloat(-6.0206f).putFloat(0.9f).putFloat(0f).putFloat(1f)
        System.arraycopy(payload, 0, fullPlain, PlayPlayConstants.OGG_HEADER_SIZE, payload.size)
        // AES-CTR is symmetric: encrypting with offset 0 yields the CDN ciphertext.
        val fullCipher = AesCtrFallback.decryptRange(key, 0L, fullPlain)

        val requests = mutableListOf<Pair<String, String?>>()
        val midDropDone = AtomicInteger(0)
        val fakeHttp = OkHttpClient.Builder()
            .addInterceptor(Interceptor { chain ->
                val req = chain.request()
                val url = req.url.toString()
                val range = req.header("Range")
                requests += url to range
                // Mirror 1 always returns 503 on open -> forces open() failover to Mirror 2.
                if (url.contains("mirror1")) {
                    return@Interceptor Response.Builder()
                        .request(req).protocol(Protocol.HTTP_1_1).code(503).message("Unavailable")
                        .body("".toResponseBody("application/octet-stream".toMediaType()))
                        .build()
                }
                val start = range?.removePrefix("bytes=")?.substringBefore('-')?.toLongOrNull() ?: 0L
                val slice = fullCipher.copyOfRange(start.toInt(), fullCipher.size)
                // Mirror 2 drops mid-stream after yielding header + 8 bytes -> forces read() failover to Mirror 3.
                if (url.contains("mirror2") && midDropDone.compareAndSet(0, 1)) {
                    val cut = PlayPlayConstants.OGG_HEADER_SIZE + 8
                    val failingStream = object : InputStream() {
                        var pos = 0
                        override fun read(): Int {
                            val b = ByteArray(1)
                            val n = read(b, 0, 1)
                            return if (n < 0) -1 else b[0].toInt() and 0xFF
                        }
                        override fun read(b: ByteArray, off: Int, len: Int): Int {
                            if (pos >= cut) throw IOException("simulated watch network drop")
                            val n = minOf(len, cut - pos)
                            System.arraycopy(slice, pos, b, off, n)
                            pos += n
                            return n
                        }
                    }
                    val body = failingStream.source().buffer().asResponseBody(
                        "application/octet-stream".toMediaType(),
                        slice.size.toLong()
                    )
                    return@Interceptor Response.Builder()
                        .request(req).protocol(Protocol.HTTP_1_1).code(206).message("Partial")
                        .body(body).build()
                }
                Response.Builder()
                    .request(req).protocol(Protocol.HTTP_1_1).code(206).message("Partial")
                    .body(slice.toResponseBody("application/octet-stream".toMediaType()))
                    .build()
            })
            .build()

        val resolved = PlayPlayResolvedTrack(
            trackId = "A".repeat(22),
            fileId = "11".repeat(20),
            audioKey = key,
            cdnUrls = listOf("https://mirror1.invalid/a", "https://mirror2.invalid/a", "https://mirror3.invalid/a")
        )
        val normObserved = AtomicReference<PlayPlayNormalization?>(null)
        val dummyStore = object : PlayPlayDesktopStore() {
            override fun isEnabled() = true
            override fun loadCredentials(): PlayPlayDesktopCredentials? = null
            override fun writeEnabled(enabled: Boolean) = Unit
            override fun writeCredentials(credentials: PlayPlayDesktopCredentials) = Unit
            override fun removeCredentials() = Unit
            override fun onChanged(enabled: Boolean, authorized: Boolean) = Unit
        }
        val dummyCrypto = object : PlayPlayCryptoBridge {
            override val isAvailable = true
            override fun extractAudioKey(obfuscatedKey: ByteArray) = key
            override fun decryptRange(audioKey: ByteArray, fileOffset: Long, encrypted: ByteArray) =
                AesCtrFallback.decryptRange(audioKey, fileOffset, encrypted)
            override fun generateEs256Pem() = ""
            override fun makeDpopJwt(pem: String, htm: String, htu: String, nonce: String?) = ""
        }
        val source = PlayPlayOggDataSource(
            request = PlayPlayTrackRequest(resolved.trackId, "Song", "Artist"),
            client = PlayPlayDesktopClient(dummyStore, crypto = dummyCrypto, httpClient = fakeHttp),
            resolvedCache = AtomicReference(resolved),
            onNormalization = { normObserved.set(it) },
            crypto = dummyCrypto,
            httpClient = fakeHttp
        )

        val openedLen = source.openRange(0L)
        assertEquals(payload.size.toLong(), openedLen)
        val norm = assertNotNull(normObserved.get()).let { normObserved.get()!! }
        assertEquals(0.5f, norm.volumeFactor(), 1e-3f)

        val out = ByteArrayOutputStream()
        val buf = ByteArray(16)
        while (true) {
            val n = source.read(buf, 0, buf.size)
            if (n == C.RESULT_END_OF_INPUT) break
            out.write(buf, 0, n)
        }
        source.close()

        assertArrayEquals(payload, out.toByteArray())
        assertEquals(3, requests.size)
        assertTrue(requests[0].first.contains("mirror1") && requests[0].second == "bytes=0-")
        assertTrue(requests[1].first.contains("mirror2") && requests[1].second == "bytes=0-")
        assertTrue(requests[2].first.contains("mirror3") && requests[2].second == "bytes=${PlayPlayConstants.OGG_HEADER_SIZE + 8}-")
    }

    @Test
    fun aesCtrFallbackSupportsArbitraryByteOffsets() {
        val key = ByteArray(16) { (0xA0 + it).toByte() }
        val fullPlain = ByteArray(256) { it.toByte() }
        // AES-CTR is symmetric: encrypting with offset 0 produces ciphertext.
        val ciphertext = AesCtrFallback.decryptRange(key, 0L, fullPlain)
        assertArrayEquals(fullPlain, AesCtrFallback.decryptRange(key, 0L, ciphertext))

        // Arbitrary unaligned offset matching Spotify's 0xA7 header boundary.
        val offset = PlayPlayConstants.OGG_HEADER_SIZE
        val sliceCipher = ciphertext.copyOfRange(offset, offset + 48)
        val slicePlain = AesCtrFallback.decryptRange(key, offset.toLong(), sliceCipher)
        assertArrayEquals(fullPlain.copyOfRange(offset, offset + 48), slicePlain)
    }

    @Test
    fun credentialsExpiryWindowRespects60SecondMargin() {
        val creds = PlayPlayDesktopCredentials(
            refreshToken = "refresh",
            dpopPrivateKeyPem = "pem",
            accessToken = "access",
            expiresAtMillis = 100_000L
        )
        assertTrue(creds.hasValidAccessToken(nowMs = 30_000L))
        assertFalse(creds.hasValidAccessToken(nowMs = 50_000L))
    }

    @Test
    fun encodesAndParsesCollectionV2ProtobufMessages() {
        val pageReq = PlayPlayProto.encodeCollectionPageRequest(
            username = "alice",
            set = "collection",
            paginationToken = "tok-1",
            limit = 300
        )
        val reqFields = PlayPlayProto.parseFields(pageReq)
        assertEquals(4, reqFields.size)
        assertEquals("alice", (reqFields[0].second as PbVal.Bytes).value.decodeToString())
        assertEquals("collection", (reqFields[1].second as PbVal.Bytes).value.decodeToString())
        assertEquals("tok-1", (reqFields[2].second as PbVal.Bytes).value.decodeToString())
        assertEquals(300L, (reqFields[3].second as PbVal.Varint).value)

        val item1 = ByteArrayOutputStream().apply {
            PlayPlayProto.encodeStringField(1, "spotify:album:" + "A".repeat(22), this)
            PlayPlayProto.encodeVarintField(2, 1_700_000_000L, this)
        }.toByteArray()
        val item2 = ByteArrayOutputStream().apply {
            PlayPlayProto.encodeStringField(1, "spotify:track:" + "B".repeat(22), this)
            PlayPlayProto.encodeVarintField(2, 1_700_000_500L, this)
            PlayPlayProto.encodeVarintField(3, 1L, this)
        }.toByteArray()
        val pageResp = ByteArrayOutputStream().apply {
            PlayPlayProto.encodeBytesField(1, item1, this)
            PlayPlayProto.encodeBytesField(1, item2, this)
            PlayPlayProto.encodeStringField(2, "next-tok", this)
        }.toByteArray()
        val parsed = PlayPlayProto.parseCollectionPageResponse(pageResp)
        assertEquals("next-tok", parsed.nextPageToken)
        assertEquals(2, parsed.items.size)
        assertEquals(CollectionItem("spotify:album:" + "A".repeat(22), 1_700_000_000L, false), parsed.items[0])
        assertEquals(CollectionItem("spotify:track:" + "B".repeat(22), 1_700_000_500L, true), parsed.items[1])

        val writeReq = PlayPlayProto.encodeCollectionWriteRequest(
            username = "alice",
            set = "collection",
            items = listOf(CollectionItem("spotify:track:" + "C".repeat(22), 1_700_000_999L, false)),
            clientUpdateId = "upd-1"
        )
        val writeFields = PlayPlayProto.parseFields(writeReq)
        assertEquals(4, writeFields.size)
        assertEquals("alice", (writeFields[0].second as PbVal.Bytes).value.decodeToString())
        assertEquals("collection", (writeFields[1].second as PbVal.Bytes).value.decodeToString())
        assertEquals("upd-1", (writeFields[3].second as PbVal.Bytes).value.decodeToString())
    }
}

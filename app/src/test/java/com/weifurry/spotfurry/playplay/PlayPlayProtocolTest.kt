package com.weifurry.spotfurry.playplay

import java.io.ByteArrayOutputStream
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
            PlayPlayProto.encodeVarintField(2, format, this)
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
}

package com.weifurry.spotfurry.playplay

internal object PlayPlayConstants {
    const val SPOTIFY_CLIENT_ID = "65b708073fc0480ea92a077233ca87bd"
    const val DESKTOP_REDIRECT_URI = "http://127.0.0.1:8898/login"
    const val DESKTOP_VERSION = "1.3.1.234.g59d6bf59"
    const val DESKTOP_USER_AGENT = "Spotify/130100234 Win32_x86_64/0 (PC desktop)"
    const val PLAYPLAY_KEY_USER_AGENT = "Spotify/1.3.1.234 Win32_x86_64/0"

    const val TOKEN_ENDPOINT = "https://accounts.spotify.com/api/token"
    const val CLIENT_TOKEN_ENDPOINT = "https://clienttoken.spotify.com/v1/clienttoken"
    const val SPCLIENT_BASE_URL = "https://spclient.wg.spotify.com"
    const val PATHFINDER_ENDPOINT = "https://api-partner.spotify.com/pathfinder/v2/query"
    const val DESKTOP_PLATFORM = "Win32_x86_64"

    const val HASH_PROFILE_ATTRIBUTES = "08ffb4730af3746e04a8301396f20875dbbce10c75243803091a9274eacc8ac0"
    const val HASH_FETCH_LIBRARY_TRACKS = "087278b20b743578a6262c2b0b4bcd20d879c503cc359a2285baf083ef944240"
    const val HASH_DECORATE_CONTEXT_TRACKS = "383de00240775c39a6afe0b1055dc562b2a3930894201f9762f3fc32a74971c7"
    const val HASH_GET_ALBUM = "6a74b456cd1735c9193d9e8ec8cc5184cad7ce13572210315229db3975964361"
    const val HASH_SEARCH_DESKTOP = "db61238974d27839a136c9dc02bfdbe3fab7635f21cf85976ebff9a1ee281345"
    const val HASH_EDITABLE_PLAYLISTS = "d5c4b8096437dcc2ac9528c91dfcd299e35b747cda2f8f75d28f41f49c5092ba"
    const val HASH_ADD_TO_PLAYLIST = "b907ad6b088d5bf7680fa81198996d58398c2d55dfcdf59fcc959e0be98a418a"
    const val HASH_ADD_TO_LIBRARY = "896ebcb47815681340860d121cb5d494e157e2a78d3950385cd54e0393c67148"
    const val HASH_REMOVE_FROM_LIBRARY = "896ebcb47815681340860d121cb5d494e157e2a78d3950385cd54e0393c67148"
    const val COLLECTION_PROTO_CONTENT_TYPE = "application/vnd.collection-v2.spotify.proto"

    const val PLAYPLAY_VERSION = 5L
    const val OGG_HEADER_SIZE = 0xA7 // 167 bytes

    val PLAYPLAY_TOKEN = byteArrayOf(
        0x02, 0x5E, 0xE5.toByte(), 0x0F,
        0x4D, 0x14, 0x89.toByte(), 0xD0.toByte(),
        0x24, 0x01, 0x28, 0x6D,
        0xF8.toByte(), 0x3F, 0x03, 0x32
    )

    val SPOTIFY_AUDIO_IV = byteArrayOf(
        0x72, 0xE0.toByte(), 0x67, 0xFB.toByte(),
        0xDD.toByte(), 0xCB.toByte(), 0xCF.toByte(), 0x77,
        0xEB.toByte(), 0xE8.toByte(), 0xBC.toByte(), 0x64,
        0x3F, 0x63, 0x0D, 0x93.toByte()
    )

    val OGG_MAGIC = byteArrayOf(0x4F, 0x67, 0x67, 0x53) // "OggS"
}

internal interface PlayPlayCryptoBridge {
    val isAvailable: Boolean
    fun extractAudioKey(obfuscatedKey: ByteArray): ByteArray
    fun decryptRange(audioKey: ByteArray, fileOffset: Long, encrypted: ByteArray): ByteArray
    fun generateEs256Pem(): String
    fun makeDpopJwt(pem: String, htm: String, htu: String, nonce: String?): String
}

/**
 * JNI wrapper for `libspotfurry_playplay.so` (pure Rust PlayPlay v5 + AES-128-CTR + DPoP ES256).
 * Keep method names and package strictly in sync with `rust/playplay_jni/src/lib.rs`.
 */
internal object PlayPlayNative : PlayPlayCryptoBridge {
    private val loaded: Boolean = try {
        System.loadLibrary("spotfurry_playplay")
        true
    } catch (_: UnsatisfiedLinkError) {
        false
    } catch (_: SecurityException) {
        false
    }

    override val isAvailable: Boolean get() = loaded

    @JvmStatic
    private external fun nativeExtractAudioKey(obfuscatedKey: ByteArray): ByteArray

    @JvmStatic
    private external fun nativeDecryptRange(audioKey: ByteArray, fileOffset: Long, encrypted: ByteArray): ByteArray

    @JvmStatic
    private external fun nativeGenerateEs256Pem(): String

    @JvmStatic
    private external fun nativeMakeDpopJwt(pem: String, htm: String, htu: String, nonce: String?): String

    override fun extractAudioKey(obfuscatedKey: ByteArray): ByteArray {
        require(obfuscatedKey.size == 16) { "obfuscatedKey must be 16 bytes" }
        check(loaded) { "PlayPlay native library is unavailable on this device/build" }
        return nativeExtractAudioKey(obfuscatedKey)
    }

    override fun decryptRange(audioKey: ByteArray, fileOffset: Long, encrypted: ByteArray): ByteArray {
        require(audioKey.size == 16) { "audioKey must be 16 bytes" }
        require(fileOffset >= 0L) { "fileOffset must be non-negative" }
        if (encrypted.isEmpty()) return ByteArray(0)
        if (loaded) return nativeDecryptRange(audioKey, fileOffset, encrypted)
        return AesCtrFallback.decryptRange(audioKey, fileOffset, encrypted)
    }

    override fun generateEs256Pem(): String {
        check(loaded) { "PlayPlay native library is unavailable on this device/build" }
        return nativeGenerateEs256Pem()
    }

    override fun makeDpopJwt(pem: String, htm: String, htu: String, nonce: String?): String {
        check(loaded) { "PlayPlay native library is unavailable on this device/build" }
        return nativeMakeDpopJwt(pem, htm, htu, nonce)
    }
}

/**
 * Standard JCE AES-128-CTR fallback/helper (big-endian 128-bit counter matching Spotify / Rust `ctr::Ctr128BE`).
 * Useful both in JVM unit tests without native .so and for low-overhead chunked streaming decryption.
 */
internal object AesCtrFallback {
    fun decryptRange(audioKey: ByteArray, fileOffset: Long, encrypted: ByteArray): ByteArray {
        require(audioKey.size == 16) { "audioKey must be 16 bytes" }
        require(fileOffset >= 0L) { "fileOffset must be non-negative" }
        if (encrypted.isEmpty()) return ByteArray(0)

        val blockIndex = fileOffset ushr 4
        val blockOffset = (fileOffset and 0x0FL).toInt()
        val iv = addCounter(PlayPlayConstants.SPOTIFY_AUDIO_IV, blockIndex)
        val cipher = javax.crypto.Cipher.getInstance("AES/CTR/NoPadding")
        cipher.init(
            javax.crypto.Cipher.DECRYPT_MODE,
            javax.crypto.spec.SecretKeySpec(audioKey, "AES"),
            javax.crypto.spec.IvParameterSpec(iv)
        )
        if (blockOffset == 0) {
            return cipher.doFinal(encrypted)
        }
        val padded = ByteArray(blockOffset + encrypted.size)
        System.arraycopy(encrypted, 0, padded, blockOffset, encrypted.size)
        val decrypted = cipher.doFinal(padded)
        return decrypted.copyOfRange(blockOffset, decrypted.size)
    }

    internal fun addCounter(baseIv: ByteArray, blocks: Long): ByteArray {
        val out = baseIv.copyOf()
        var carry = blocks
        var i = 15
        while (i >= 0 && carry != 0L) {
            val sum = (out[i].toInt() and 0xFF) + (carry and 0xFFL)
            out[i] = (sum and 0xFFL).toByte()
            carry = (carry ushr 8) + (sum ushr 8)
            i--
        }
        return out
    }
}

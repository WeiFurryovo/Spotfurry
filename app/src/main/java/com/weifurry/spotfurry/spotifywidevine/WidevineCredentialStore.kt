package com.weifurry.spotfurry.spotifywidevine

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.KeyStore
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

@Serializable
internal data class WidevineStoredAuth(
    val spDc: String,
    val deviceId: String,
    val customUserAgent: String? = null,
    val webAccessToken: String = "",
    val webAccessTokenExpiryMs: Long = 0L,
    val clientToken: String = "",
    val clientTokenExpiryMs: Long = 0L
)

internal interface WidevineAuthStore {
    fun load(): WidevineStoredAuth?
    fun save(auth: WidevineStoredAuth)
    fun clear()
    fun hasCredentials(): Boolean = runCatching { load()?.spDc?.isNotBlank() == true }.getOrDefault(false)
    fun getOrCreateDeviceId(): String =
        runCatching { load()?.deviceId }.getOrNull()?.takeIf { isValidHexDeviceId(it) }
            ?: generateSpotifyDeviceId()
}

internal class InvalidUserAgentException(message: String) : IllegalArgumentException(message)

/**
 * Parses a user-provided `sp_dc` input copied from a browser signed into open.spotify.com.
 * Accepts a bare cookie value, `sp_dc=...`, or a full `Cookie:` / `document.cookie` header.
 */
internal fun parseSpDcInput(raw: String): String? {
    var text = unquoteCookieField(raw.trim())
    if (text.isEmpty()) return null
    if (text.startsWith("cookie:", ignoreCase = true)) {
        text = text.substring("cookie:".length).trim()
    }
    var value: String? = null
    if (text.contains(';') || STARTS_WITH_COOKIE_NAME.containsMatchIn(text)) {
        for (part in text.split(';')) {
            val pair = part.trim()
            val eq = pair.indexOf('=')
            if (eq <= 0) continue
            if (pair.substring(0, eq).trim() == "sp_dc") {
                value = pair.substring(eq + 1).trim()
                break
            }
        }
        if (value == null) return null
    } else {
        value = text
    }
    val cleaned = unquoteCookieField(value)
    if (cleaned.length < MIN_SP_DC_LENGTH || !COOKIE_VALUE_REGEX.matches(cleaned)) {
        return null
    }
    return cleaned
}

/**
 * Parses an optional browser User-Agent header copied alongside `sp_dc`.
 * Returns null if blank; throws [InvalidUserAgentException] for unsafe/non-ASCII values.
 */
internal fun parseUserAgentInput(raw: String?): String? {
    if (raw == null) return null
    var text = unquoteCookieField(raw.trim())
    if (text.startsWith("user-agent:", ignoreCase = true)) {
        text = unquoteCookieField(text.substring("user-agent:".length).trim())
    }
    if (text.isEmpty()) return null
    if (text.length > MAX_MANUAL_USER_AGENT_LENGTH) {
        throw InvalidUserAgentException("User-Agent 过长（最多 $MAX_MANUAL_USER_AGENT_LENGTH 字符）")
    }
    if (text.any { it.code < 0x20 || it.code > 0x7e }) {
        throw InvalidUserAgentException("User-Agent 包含非法控制字符或非 ASCII 字符")
    }
    return text
}

internal fun generateSpotifyDeviceId(): String {
    val bytes = ByteArray(20)
    SecureRandom().nextBytes(bytes)
    return bytes.joinToString("") { "%02x".format(it) }
}

internal fun isValidHexDeviceId(value: String): Boolean = HEX_40_REGEX.matches(value)

private fun unquoteCookieField(text: String): String {
    if (text.length >= 2) {
        val first = text.first()
        val last = text.last()
        if ((first == '"' || first == '\'') && first == last) {
            return text.substring(1, text.length - 1).trim()
        }
    }
    return text
}

private const val MIN_SP_DC_LENGTH = 32
private const val MAX_MANUAL_USER_AGENT_LENGTH = 512
private val COOKIE_VALUE_REGEX = Regex("^[A-Za-z0-9._~%+/=-]+$")
private val STARTS_WITH_COOKIE_NAME = Regex("^[A-Za-z_][A-Za-z0-9_\\-]{0,40}\\s*=")
private val HEX_40_REGEX = Regex("^[0-9a-f]{40}$")

/**
 * AndroidKeyStore-protected AES-256-GCM store for Spotify Widevine web session credentials.
 * Completely independent from SpotifyTokenStore and LibrespotCredentialStore so credentials
 * never leak or collide across playback backends.
 */
internal class WidevineCredentialStore(context: Context) : WidevineAuthStore {
    private val preferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val json = Json { ignoreUnknownKeys = true }

    @Synchronized
    override fun load(): WidevineStoredAuth? {
        val encrypted = preferences.getString(ENVELOPE, null) ?: return null
        val bytes = Base64.getDecoder().decode(encrypted)
        check(bytes.size > IV_SIZE + TAG_BITS / 8)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(
            Cipher.DECRYPT_MODE,
            key(create = false),
            GCMParameterSpec(TAG_BITS, bytes, 0, IV_SIZE)
        )
        cipher.updateAAD(ENVELOPE.toByteArray())
        val plaintext = cipher.doFinal(bytes, IV_SIZE, bytes.size - IV_SIZE)
        return try {
            val decoded = json.decodeFromString<WidevineStoredAuth>(plaintext.decodeToString())
            if (decoded.spDc.isBlank()) null else decoded
        } finally {
            plaintext.fill(0)
        }
    }

    @Synchronized
    override fun save(auth: WidevineStoredAuth) {
        require(auth.spDc.isNotBlank())
        val stableDeviceId =
            auth.deviceId.takeIf { isValidHexDeviceId(it) } ?: getOrCreateDeviceId()
        val payload = auth.copy(deviceId = stableDeviceId)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key(create = true))
        val iv = cipher.iv
        check(iv.size == IV_SIZE)
        cipher.updateAAD(ENVELOPE.toByteArray())
        val plaintext = json.encodeToString(payload).encodeToByteArray()
        val encrypted = try {
            Base64.getEncoder().encodeToString(iv + cipher.doFinal(plaintext))
        } finally {
            plaintext.fill(0)
        }
        check(
            preferences.edit()
                .putString(ENVELOPE, encrypted)
                .putString(DEVICE_ID_KEY, stableDeviceId)
                .commit()
        )
    }

    @Synchronized
    override fun clear() {
        check(preferences.edit().remove(ENVELOPE).commit())
    }

    @Synchronized
    override fun hasCredentials(): Boolean = preferences.contains(ENVELOPE)

    @Synchronized
    override fun getOrCreateDeviceId(): String {
        val existing = preferences.getString(DEVICE_ID_KEY, null)?.takeIf { isValidHexDeviceId(it) }
        if (existing != null) return existing
        val created = generateSpotifyDeviceId()
        preferences.edit().putString(DEVICE_ID_KEY, created).commit()
        return created
    }

    private fun key(create: Boolean): SecretKey {
        val store = KeyStore.getInstance(PROVIDER).apply { load(null) }
        val existing = store.getKey(ALIAS, null)
        if (existing != null) return existing as SecretKey
        check(create && !store.containsAlias(ALIAS))
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, PROVIDER)
        generator.init(
            KeyGenParameterSpec.Builder(
                ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            )
                .setKeySize(256)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setRandomizedEncryptionRequired(true)
                .build()
        )
        return generator.generateKey()
    }

    private companion object {
        const val PREFS_NAME = "spotfurry_widevine"
        const val PROVIDER = "AndroidKeyStore"
        const val ALIAS = "com.weifurry.spotfurry.widevine.v1"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val IV_SIZE = 12
        const val TAG_BITS = 128
        const val ENVELOPE = "widevine_web_session_v1"
        const val DEVICE_ID_KEY = "device_id"
    }
}

package com.weifurry.spotfurry.spotifynative

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.KeyStore
import java.util.Base64
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

@Serializable
internal data class LibrespotStoredAuth(
    val credentialsJson: String,
    val deviceId: String
)

internal interface LibrespotAuthStore {
    fun load(): LibrespotStoredAuth?
    fun save(auth: LibrespotStoredAuth)
    fun clear()
    fun hasCredentials(): Boolean = runCatching { load() != null }.getOrDefault(false)
    fun getOrCreateDeviceId(): String =
        runCatching { load()?.deviceId }.getOrNull()?.takeIf { it.isNotBlank() }
            ?: UUID.randomUUID().toString()
}

/**
 * AndroidKeyStore-protected store for reusable librespot credentials.
 * Completely independent from SpotifyTokenStore so native playback credentials
 * and Web API library/remote tokens never overwrite or leak into each other.
 */
internal class LibrespotCredentialStore(context: Context) : LibrespotAuthStore {
    private val preferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val json = Json { ignoreUnknownKeys = true }

    @Synchronized
    override fun load(): LibrespotStoredAuth? {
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
            val decoded = json.decodeFromString<LibrespotStoredAuth>(plaintext.decodeToString())
            if (decoded.credentialsJson.isBlank()) null else decoded
        } finally {
            plaintext.fill(0)
        }
    }

    @Synchronized
    override fun save(auth: LibrespotStoredAuth) {
        require(auth.credentialsJson.isNotBlank())
        val stableDeviceId = auth.deviceId.ifBlank { getOrCreateDeviceId() }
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
        val existing = preferences.getString(DEVICE_ID_KEY, null)?.takeIf { it.isNotBlank() }
        if (existing != null) return existing
        val created = UUID.randomUUID().toString()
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
        const val PREFS_NAME = "spotfurry_librespot"
        const val PROVIDER = "AndroidKeyStore"
        const val ALIAS = "com.weifurry.spotfurry.librespot.v1"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val IV_SIZE = 12
        const val TAG_BITS = 128
        const val ENVELOPE = "librespot_credentials_v1"
        const val DEVICE_ID_KEY = "device_id"
    }
}

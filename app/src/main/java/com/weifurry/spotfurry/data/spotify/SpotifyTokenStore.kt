package com.weifurry.spotfurry.data.spotify

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.KeyStore
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

internal class SpotifyTokenStore(context: Context) : SpotifySessionStore {
    private val preferences = context.applicationContext.getSharedPreferences(
        "spotfurry_spotify", Context.MODE_PRIVATE
    )
    override val state: SpotifySessionState get() = sharedState

    // SpotifySession serializes all accesses using sharedState, even across Activity instances.
    override fun load(): SpotifyTokens? {
        val encrypted = preferences.getString(ENVELOPE, null)
        if (encrypted != null) {
            val bytes = Base64.getDecoder().decode(encrypted)
            check(bytes.size > IV_SIZE + TAG_BITS / 8)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, key(create = false), GCMParameterSpec(TAG_BITS, bytes, 0, IV_SIZE))
            cipher.updateAAD(ENVELOPE.toByteArray())
            val plaintext = cipher.doFinal(bytes, IV_SIZE, bytes.size - IV_SIZE)
            return try {
                Json.decodeFromString<SpotifyTokens>(plaintext.decodeToString())
            } finally {
                plaintext.fill(0)
            }
        }

        val access = preferences.getString(LEGACY_ACCESS, null) ?: return null
        val expiresAt = preferences.getLong(LEGACY_EXPIRY, 0L)
        if (!access.isToken() || expiresAt <= System.currentTimeMillis()) {
            clear()
            return null
        }
        val legacy = SpotifyTokens(access, expiresAt)
        try {
            save(legacy)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // A temporarily unavailable Keystore must not strand a valid pre-upgrade
            // login. Never fall back to *writing* plaintext, even for legacy pairings.
        }
        return legacy
    }

    override fun save(tokens: SpotifyTokens) {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        // Use a new, provider-generated IV for every write, including rotations.
        cipher.init(Cipher.ENCRYPT_MODE, key(create = true))
        val iv = cipher.iv
        check(iv.size == IV_SIZE)
        cipher.updateAAD(ENVELOPE.toByteArray())
        val plaintext = Json.encodeToString(tokens).encodeToByteArray()
        val encrypted = try {
            Base64.getEncoder().encodeToString(iv + cipher.doFinal(plaintext))
        } finally {
            plaintext.fill(0)
        }
        // A single editor replaces both tokens, metadata and any old plaintext together.
        check(preferences.edit().putString(ENVELOPE, encrypted)
            .remove(LEGACY_ACCESS).remove(LEGACY_EXPIRY).commit())
    }

    override fun clear() {
        check(preferences.edit().remove(ENVELOPE)
            .remove(LEGACY_ACCESS).remove(LEGACY_EXPIRY).commit())
    }

    private fun key(create: Boolean): SecretKey {
        val store = KeyStore.getInstance(PROVIDER).apply { load(null) }
        val existing = store.getKey(ALIAS, null)
        if (existing != null) return existing as SecretKey
        check(create && !store.containsAlias(ALIAS))
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, PROVIDER)
        generator.init(
            KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setKeySize(256)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setRandomizedEncryptionRequired(true)
                .build()
        )
        return generator.generateKey()
    }

    private companion object {
        val sharedState = SpotifySessionState()
        const val PROVIDER = "AndroidKeyStore"
        const val ALIAS = "com.weifurry.spotfurry.spotify.v1"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val IV_SIZE = 12
        const val TAG_BITS = 128
        const val ENVELOPE = "spotify_session_v1"
        const val LEGACY_ACCESS = "access_token"
        const val LEGACY_EXPIRY = "expires_at_millis"
    }
}

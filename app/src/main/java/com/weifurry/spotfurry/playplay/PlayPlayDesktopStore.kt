package com.weifurry.spotfurry.playplay

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.KeyStore
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

@Serializable
internal data class PlayPlayDesktopCredentials(
    val clientId: String = PlayPlayConstants.SPOTIFY_CLIENT_ID,
    val refreshToken: String,
    val dpopPrivateKeyPem: String,
    val accessToken: String = "",
    val expiresAtMillis: Long = 0L,
    val accountGeneration: Long = 0L
) {
    fun hasValidAccessToken(nowMs: Long = System.currentTimeMillis()): Boolean =
        accessToken.isNotBlank() && expiresAtMillis - 60_000L > nowMs
}

internal abstract class PlayPlayDesktopStore {
    // All instances share one preferences file. This write stamp is NOT the account revision:
    // it also invalidates in-flight refreshes across logout/login or disable/enable (ABA).
    private companion object {
        val writeLock = Any()
        var writeStamp = 0L
    }

    class Snapshot(val credentials: PlayPlayDesktopCredentials, val stamp: Long)

    abstract fun isEnabled(): Boolean
    abstract fun loadCredentials(): PlayPlayDesktopCredentials?
    protected abstract fun writeEnabled(enabled: Boolean)
    protected abstract fun writeCredentials(credentials: PlayPlayDesktopCredentials)
    protected abstract fun removeCredentials()
    protected abstract fun onChanged(enabled: Boolean, authorized: Boolean)

    fun setEnabled(enabled: Boolean) = synchronized(writeLock) {
        writeEnabled(enabled)
        writeStamp++
        onChanged(enabled, runCatching { loadCredentials() != null }.getOrDefault(false))
    }

    fun saveCredentials(credentials: PlayPlayDesktopCredentials) = synchronized(writeLock) {
        writeCredentials(credentials)
        writeStamp++
        onChanged(isEnabled(), true)
    }

    fun clearCredentials() = synchronized(writeLock) {
        removeCredentials()
        writeStamp++
        onChanged(isEnabled(), false)
    }

    fun loadSnapshot(): Snapshot? = synchronized(writeLock) {
        loadCredentials()?.let { Snapshot(it, writeStamp) }
    }

    fun rotateCredentials(expected: Snapshot, refreshed: PlayPlayDesktopCredentials): Boolean =
        synchronized(writeLock) {
            val original = expected.credentials
            if (expected.stamp != writeStamp || !isEnabled() ||
                refreshed.accountGeneration != original.accountGeneration ||
                refreshed.clientId != original.clientId ||
                refreshed.dpopPrivateKeyPem != original.dpopPrivateKeyPem ||
                loadCredentials() != original
            ) return@synchronized false

            writeCredentials(refreshed)
            writeStamp++
            true
        }
}

internal class AndroidPlayPlayDesktopStore(context: Context) : PlayPlayDesktopStore() {
    private val preferences = context.applicationContext.getSharedPreferences(
        PREFS_NAME, Context.MODE_PRIVATE
    )

    override fun isEnabled(): Boolean = preferences.getBoolean(KEY_ENABLED, false)

    override fun writeEnabled(enabled: Boolean) {
        preferences.edit().putBoolean(KEY_ENABLED, enabled).apply()
    }

    override fun onChanged(enabled: Boolean, authorized: Boolean) =
        PlayPlayStateBus.onChanged(enabled, authorized)

    override fun loadCredentials(): PlayPlayDesktopCredentials? {
        val encrypted = preferences.getString(ENVELOPE, null) ?: return null
        val bytes = Base64.getDecoder().decode(encrypted)
        check(bytes.size > IV_SIZE + TAG_BITS / 8)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, key(create = false), GCMParameterSpec(TAG_BITS, bytes, 0, IV_SIZE))
        cipher.updateAAD(ENVELOPE.toByteArray())
        val plaintext = cipher.doFinal(bytes, IV_SIZE, bytes.size - IV_SIZE)
        return try {
            Json.decodeFromString<PlayPlayDesktopCredentials>(plaintext.decodeToString())
        } finally {
            plaintext.fill(0)
        }
    }

    override fun writeCredentials(credentials: PlayPlayDesktopCredentials) {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key(create = true))
        val iv = cipher.iv
        check(iv.size == IV_SIZE)
        cipher.updateAAD(ENVELOPE.toByteArray())
        val plaintext = Json.encodeToString(credentials).encodeToByteArray()
        val encrypted = try {
            Base64.getEncoder().encodeToString(iv + cipher.doFinal(plaintext))
        } finally {
            plaintext.fill(0)
        }
        check(preferences.edit().putString(ENVELOPE, encrypted).commit())
    }

    override fun removeCredentials() {
        check(preferences.edit().remove(ENVELOPE).commit())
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
        const val PREFS_NAME = "spotfurry_playplay_desktop"
        const val KEY_ENABLED = "use_desktop_playplay_api"
        const val PROVIDER = "AndroidKeyStore"
        const val ALIAS = "com.weifurry.spotfurry.playplay.v1"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val IV_SIZE = 12
        const val TAG_BITS = 128
        const val ENVELOPE = "playplay_desktop_v1"
    }
}

internal data class PlayPlayToggleSnapshot(
    val enabled: Boolean = false,
    val authorized: Boolean = false,
    val nativeLoaded: Boolean = PlayPlayNative.isAvailable,
    val revision: Long = 0L
)

internal object PlayPlayStateBus {
    private val state = MutableStateFlow(PlayPlayToggleSnapshot())
    val flow = state.asStateFlow()

    fun sync(store: PlayPlayDesktopStore) {
        val enabled = store.isEnabled()
        val authorized = runCatching { store.loadCredentials() != null }.getOrDefault(false)
        onChanged(enabled, authorized)
    }

    fun onChanged(enabled: Boolean, authorized: Boolean) {
        val prev = state.value
        state.value = PlayPlayToggleSnapshot(
            enabled = enabled,
            authorized = authorized,
            nativeLoaded = PlayPlayNative.isAvailable,
            revision = prev.revision + 1L
        )
    }
}

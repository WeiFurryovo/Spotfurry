package com.weifurry.spotfurry.audio

import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioManager

/**
 * Pure-Kotlin media output eligibility check matching [AudioDeviceInfo] type constants.
 * Always allows safe external media outputs (Bluetooth A2DP/BLE, wired/USB headphones, etc.).
 * Allows the built-in watch speaker (`TYPE_BUILTIN_SPEAKER = 2`) when [requireHeadphonesOnly]
 * is `false`, while still rejecting earpiece (`1`) and voice-only Bluetooth SCO (`7`).
 */
internal fun isPlayableMediaOutputType(
    deviceType: Int,
    requireHeadphonesOnly: Boolean
): Boolean {
    if (isSafeExternalMediaOutputType(deviceType)) return true
    return !requireHeadphonesOnly && deviceType == DEVICE_TYPE_BUILTIN_SPEAKER
}

internal object AudioOutputPolicy {
    private const val PREFS_NAME = "spotfurry_audio_prefs"
    private const val KEY_REQUIRE_HEADPHONES_ONLY = "require_headphones_only"

    fun isHeadphonesOnly(context: Context): Boolean =
        context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_REQUIRE_HEADPHONES_ONLY, false)

    fun setHeadphonesOnly(context: Context, enabled: Boolean) {
        context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_REQUIRE_HEADPHONES_ONLY, enabled)
            .apply()
    }

    fun hasAllowedOutput(context: Context, audioManager: AudioManager): Boolean {
        val headphonesOnly = isHeadphonesOnly(context)
        return audioManager
            .getDevices(AudioManager.GET_DEVICES_OUTPUTS)
            .any { isPlayableMediaOutputType(it.type, headphonesOnly) }
    }

    fun hasExternalHeadphoneOutput(audioManager: AudioManager): Boolean =
        audioManager
            .getDevices(AudioManager.GET_DEVICES_OUTPUTS)
            .any { isSafeExternalMediaOutputType(it.type) }

    fun didExternalHeadphonesDisconnect(
        removedDevices: Array<out AudioDeviceInfo>?,
        audioManager: AudioManager
    ): Boolean =
        removedDevices?.any { isSafeExternalMediaOutputType(it.type) } == true &&
            !hasExternalHeadphoneOutput(audioManager)
}

private const val DEVICE_TYPE_BUILTIN_SPEAKER = 2

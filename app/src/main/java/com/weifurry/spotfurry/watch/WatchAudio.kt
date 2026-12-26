package com.weifurry.spotfurry.watch

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import androidx.core.content.ContextCompat
import com.weifurry.spotfurry.audio.AudioOutputPolicy

internal class WatchAudio(private val context: Context, private val lost: (WatchIssue) -> Unit) {
    private val manager = context.getSystemService(AudioManager::class.java)
    private val power = context.getSystemService(PowerManager::class.java)
    private val handler = Handler(Looper.getMainLooper())
    private val wake = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Spotfurry:WatchPlayback")
        .apply { setReferenceCounted(false) }
    private var focusHeld = false
    private val focus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
        .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
        .setWillPauseWhenDucked(true)
        .setOnAudioFocusChangeListener({ change ->
            if (focusHeld && change < 0) lost(WatchIssue("W-FOCUS", "其他应用需要声音，手表播放已停止。"))
        }, handler).build()
    private val noisy = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == AudioManager.ACTION_AUDIO_BECOMING_NOISY) disconnected()
        }
    }
    private val devices = object : AudioDeviceCallback() {
        override fun onAudioDevicesRemoved(removed: Array<out AudioDeviceInfo>?) {
            if (!available() || AudioOutputPolicy.didExternalHeadphonesDisconnect(removed, manager)) disconnected()
        }
    }

    val interactive get() = power.isInteractive

    fun available() = AudioOutputPolicy.hasAllowedOutput(context, manager)

    fun observe() {
        ContextCompat.registerReceiver(context, noisy, IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY),
            ContextCompat.RECEIVER_NOT_EXPORTED)
        manager.registerAudioDeviceCallback(devices, handler)
    }

    fun acquire(): Boolean {
        if (!available()) {
            disconnected()
            return false
        }
        if (!focusHeld) {
            focusHeld = manager.requestAudioFocus(focus) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
            if (!focusHeld) {
                lost(WatchIssue("W-FOCUS", "手表未授予音频焦点，请稍后重试。"))
                return false
            }
        }
        wake.acquire(90_000L)
        return true
    }

    private fun disconnected() = lost(WatchIssue("W-OUTPUT", "耳机已断开或没有可用输出。连接耳机后再播放。"))

    fun releaseFocus() {
        if (wake.isHeld) wake.release()
        if (!focusHeld) return
        focusHeld = false
        manager.abandonAudioFocusRequest(focus)
    }

    fun close() {
        runCatching { context.unregisterReceiver(noisy) }
        manager.unregisterAudioDeviceCallback(devices)
        releaseFocus()
    }
}

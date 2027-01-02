package com.weifurry.spotfurry.presentation

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

internal object LaunchNavigationBus {
    const val EXTRA_DEST = "com.weifurry.spotfurry.EXTRA_LAUNCH_DEST"
    const val DEST_PLAYER = "player"
    const val DEST_HOME = "home"
    const val DEST_LIKED = "liked"

    private val pending = MutableStateFlow<String?>(null)
    val destination = pending.asStateFlow()

    fun offer(dest: String?) {
        val clean = dest?.trim()?.takeIf { it.isNotEmpty() } ?: return
        pending.value = clean
    }

    fun consume(expected: String): Boolean {
        if (pending.value != expected) return false
        pending.value = null
        return true
    }
}

class MainActivity : ComponentActivity() {
    private val requestNotificationPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { _ -> }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        maybeRequestNotificationPermission()
        handleLaunchIntent(intent)
        setContent {
            SpotfurryApp()
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleLaunchIntent(intent)
    }

    private fun handleLaunchIntent(intent: Intent?) {
        val dest = intent?.getStringExtra(LaunchNavigationBus.EXTRA_DEST)
            ?: when (intent?.action) {
                "com.google.android.wearable.action.MEDIA_CONTROLS",
                "com.google.wear.services.media.action.REMOTE_MEDIA_ACTIVITY" -> LaunchNavigationBus.DEST_PLAYER
                else -> null
            }
        LaunchNavigationBus.offer(dest)
    }

    private fun maybeRequestNotificationPermission() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED
        ) return
        val prefs = getSharedPreferences("spotfurry_system", Context.MODE_PRIVATE)
        if (prefs.getBoolean("asked_post_notifications", false)) return
        prefs.edit().putBoolean("asked_post_notifications", true).apply()
        requestNotificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
    }
}

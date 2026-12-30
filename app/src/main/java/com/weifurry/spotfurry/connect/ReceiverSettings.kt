package com.weifurry.spotfurry.connect

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

internal enum class ReceiverStatus {
    IDLE, CONNECTING, ONLINE, OTHER_ACTIVE, UNCONFIRMED, FAILED, DENIED, RATE_LIMITED
}

internal object ReceiverSettings {
    private const val KEY_ENABLED = "enabled"
    private val optIn = MutableStateFlow(false)
    private val enabledFlow = optIn.asStateFlow()
    private var initialized = false

    // Only the opt-in persists. The service reports the live connection state.
    val status: MutableStateFlow<ReceiverStatus> = MutableStateFlow(ReceiverStatus.IDLE)

    private fun preferences(context: Context) =
        context.applicationContext.getSharedPreferences("connect_receiver", Context.MODE_PRIVATE)

    @Synchronized
    fun enabled(context: Context): StateFlow<Boolean> {
        if (!initialized) {
            optIn.value = preferences(context).getBoolean(KEY_ENABLED, false)
            initialized = true
        }
        return enabledFlow
    }

    @Synchronized
    fun setEnabled(context: Context, enabled: Boolean) {
        preferences(context).edit().putBoolean(KEY_ENABLED, enabled).apply()
        initialized = true
        optIn.value = enabled
    }
}

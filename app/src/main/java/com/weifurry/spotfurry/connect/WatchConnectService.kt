package com.weifurry.spotfurry.connect

import android.content.Context
import android.os.Build
import com.weifurry.spotfurry.data.spotify.LibraryOrigin
import com.weifurry.spotfurry.playback.WatchQueueLease
import com.weifurry.spotfurry.playback.watchPlayback
import com.weifurry.spotfurry.playplay.PlayPlayStateBus
import com.weifurry.spotfurry.playplay.libraryRevision
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

internal fun WatchQueueLease?.eligible(enabled: Boolean, revision: Long?) = this?.takeIf {
    enabled && it.owner.origin == LibraryOrigin.LOCAL && it.owner.generation == revision
}

/** Owned by LocalAudioService, not the Activity. No separate foreground service or wake lock. */
internal class WatchConnectService(
    context: Context, transport: () -> ConnectTransport, owner: () -> Long?, position: () -> Long?,
    advancing: () -> Boolean, safeOutput: () -> Boolean, resume: (Long) -> Boolean
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val enabled = ReceiverSettings.enabled(context)
    private val output = MutableStateFlow(false)
    fun outputChanged(playing: Boolean) { output.value = playing }

    init {
        val leases = watchPlayback.queue.connectLease
        val accounts = PlayPlayStateBus.flow
        scope.launch {
            combine(leases, enabled, accounts) { queue, allow, account ->
                queue.eligible(allow, account.libraryRevision)
            }.distinctUntilChanged().collectLatest { lease ->
                ReceiverSettings.status.value = ReceiverReport(ReceiverStatus.IDLE)
                if (lease == null) return@collectLatest
                val job = kotlinx.coroutines.currentCoroutineContext()
                fun valid() = job.isActive &&
                    leases.value.eligible(enabled.value, accounts.value.libraryRevision) === lease
                val playback = WatchReceiverPlayback(watchPlayback, lease, ::valid, owner, position,
                    advancing, safeOutput, resume)
                // Do not turn UI position samples into network requests. Read the clock directly
                // from the player on state transitions and at heartbeat intervals only.
                val phases = watchPlayback.active.map { it?.id to it?.track?.phase }.distinctUntilChanged()
                val changes = combine(phases, watchPlayback.queue.view, output) { _, _, _ -> Unit }
                val persistentDeviceId = ReceiverSettings.deviceId(context)
                ConnectReceiver(
                    transport = transport(),
                    name = Build.MODEL.orEmpty(),
                    timing = ConnectTiming(backoffMs = listOf(2_000L, 4_000L, 8_000L, 16_000L, 32_000L)),
                    deviceId = { persistentDeviceId }
                ).run(lease.owner, playback, changes, ::valid) {
                    if (valid()) ReceiverSettings.status.value = it
                }
            }
        }
    }

    fun close() {
        scope.cancel()
        ReceiverSettings.status.value = ReceiverReport(ReceiverStatus.IDLE)
    }
}

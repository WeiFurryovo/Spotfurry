package com.weifurry.spotfurry.audio

import android.content.ComponentName
import android.content.Context
import android.os.Bundle
import androidx.core.content.ContextCompat
import androidx.media3.session.MediaController
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionToken
import com.google.common.util.concurrent.ListenableFuture
import com.weifurry.spotfurry.audio.LocalAudioService.Companion.toTrialSnapshotOrNull
import com.weifurry.spotfurry.playback.WatchPhase
import com.weifurry.spotfurry.playback.WatchSource
import com.weifurry.spotfurry.playback.WatchStartResult
import com.weifurry.spotfurry.playback.watchPlayback
import java.util.concurrent.Executor
import kotlinx.coroutines.CompletableDeferred

/** Main thread, at most one idle transport. Take removes it before the old session is retired,
 * so release of that session never disconnects an in-flight replacement. */
internal class IdleTransport<T : Any>(private val release: (T) -> Unit) {
    private var saved: Pair<Long, T>? = null

    fun park(owner: Long, value: T) {
        clear()
        saved = owner to value
    }

    fun take(owner: Long?): T? {
        val (id, value) = saved ?: return null
        saved = null
        if (owner == id) return value
        release(value)
        return null
    }

    fun disconnected(value: T) {
        if (saved?.second === value) clear()
    }

    fun clear() {
        val value = saved?.second ?: return
        saved = null
        release(value)
    }
}

private val idle = IdleTransport<StartConnection> { MediaController.releaseFuture(it.future) }
internal fun releaseIdleStartConnection() = idle.clear()

private class StartConnection(context: Context) : MediaController.Listener {
    var feedback: WatchStartFeedback? = null
    var connected: MediaController? = null
    val future = MediaController.Builder(context, SessionToken(context, ComponentName(context, LocalAudioService::class.java)))
        .setListener(this).buildAsync()

    override fun onExtrasChanged(controller: MediaController, extras: Bundle) {
        feedback?.observe(extras.startSnapshot())
    }

    override fun onDisconnected(controller: MediaController) {
        connected = null
        feedback?.disconnected()
        idle.disconnected(this)
    }
}

/** Reuse the active queue's connection, never its command, receipt, or authorization. */
internal suspend fun Context.startLocalSession(
    action: String,
    args: Bundle,
    current: () -> Boolean
): WatchStartResult {
    val feedback = WatchStartFeedback()
    val executor = ContextCompat.getMainExecutor(this)
    val catalog = action == LocalAudioService.ACTION_PLAYPLAY_START
    val expected = watchPlayback.nextSessionId
    val prior = watchPlayback.active.value?.id?.takeIf { catalog && watchPlayback.queue.canReplace(it) }
    val warm = idle.take(prior)
    val connection = if (warm?.connected?.isConnected == true) warm else {
        warm?.let { MediaController.releaseFuture(it.future) }
        StartConnection(applicationContext)
    }
    connection.feedback = feedback
    var keep = false
    try {
        val result = feedback.start(current, connect = {
            connection.connected ?: connection.future.awaitOn(executor).also { connection.connected = it }
        }) { controller ->
            val command = SessionCommand(action, Bundle.EMPTY)
            args.putLong(LocalAudioService.EXTRA_START_ATTEMPT, feedback.attempt)
            watchStarts.arm(feedback.attempt, current)
            try {
                val reply = controller.sendCustomCommand(command, args).awaitOn(executor)
                StartReply(reply.resultCode, reply.extras.startSnapshot())
            } finally {
                watchStarts.discard(feedback.attempt)
            }
        }
        val live = watchPlayback.active.value
        keep = catalog && result == WatchStartResult.Playing && live?.id == expected &&
            live.source == WatchSource.PLAYPLAY && live.track.phase == WatchPhase.PLAYING &&
            connection.connected?.isConnected == true
        return result
    } finally {
        connection.feedback = null
        if (keep) idle.park(expected, connection) else MediaController.releaseFuture(connection.future)
    }
}

private fun Bundle.startSnapshot() = StartSnapshot(
    getLong(LocalAudioService.EXTRA_START_ATTEMPT), toTrialSnapshotOrNull()?.phase,
    getInt(LocalAudioService.EXTRA_PLAYER_ERROR).takeIf { it > 0 }
)

// get() runs only after completion. A late connection cannot dispatch work after cancellation.
private suspend fun <T> ListenableFuture<T>.awaitOn(executor: Executor): T {
    val value = CompletableDeferred<T>()
    addListener({
        try {
            value.complete(get())
        } catch (failure: Exception) {
            // A cancelled Media3 future is a transport failure, not cancellation of our UI job.
            value.completeExceptionally(IllegalStateException("Media session unavailable", failure))
        }
    }, executor)
    return value.await()
}

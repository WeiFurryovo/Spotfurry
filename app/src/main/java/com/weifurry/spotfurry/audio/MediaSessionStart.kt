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
import com.weifurry.spotfurry.playback.WatchStartResult
import java.util.concurrent.Executor
import kotlinx.coroutines.CompletableDeferred

/** Called on main. Keep the controller bound through preparation, not just through the initial ACK. */
internal suspend fun Context.startLocalSession(
    action: String,
    args: Bundle,
    current: () -> Boolean
): WatchStartResult {
    val feedback = WatchStartFeedback()
    val executor = ContextCompat.getMainExecutor(this)
    val token = SessionToken(this, ComponentName(this, LocalAudioService::class.java))
    val listener = object : MediaController.Listener {
        override fun onExtrasChanged(controller: MediaController, extras: Bundle) {
            feedback.observe(extras.startSnapshot())
        }

        override fun onDisconnected(controller: MediaController) = feedback.disconnected()
    }
    val future = MediaController.Builder(this, token).setListener(listener).buildAsync()
    try {
        return feedback.start(current, connect = { future.awaitOn(executor) }) { controller ->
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
    } finally {
        MediaController.releaseFuture(future)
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

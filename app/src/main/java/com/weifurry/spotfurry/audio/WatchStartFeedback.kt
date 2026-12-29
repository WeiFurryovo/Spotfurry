package com.weifurry.spotfurry.audio

import androidx.media3.session.SessionError
import androidx.media3.session.SessionResult
import com.weifurry.spotfurry.playback.WatchStartResult
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull

internal data class StartSnapshot(val attempt: Long, val phase: TrialPhase?, val errorCode: Int? = null)
internal data class StartReply(val resultCode: Int, val snapshot: StartSnapshot)

/** Main looper only. Re-check ownership on actual delivery, not just before sending over
 * Media3. A late command after timeout, lost output, or cancellation must not restart audio. */
internal class StartDelivery {
    private val pending = mutableMapOf<Long, () -> Boolean>()
    fun arm(attempt: Long, valid: () -> Boolean) { pending[attempt] = valid }
    fun consume(attempt: Long) = pending.remove(attempt)?.invoke() == true
    fun discard(attempt: Long) { pending.remove(attempt) }
}

internal val watchStarts = StartDelivery()

/** One short-lived observer per tap. Extras may arrive before the command's future completes. */
internal class WatchStartFeedback(
    private val connectionMs: Long = 5_000L,
    private val replyMs: Long = 5_000L,
    // Allow the service's 30 s preparation timer to report its own outcome first.
    private val preparationMs: Long = 32_000L
) {
    val attempt = serial.incrementAndGet()
    private val terminal = CompletableDeferred<WatchStartResult>()

    fun disconnected() { terminal.complete(WatchStartResult.Disconnected) }

    fun observe(snapshot: StartSnapshot) {
        if (snapshot.attempt != attempt) return
        val result = when (snapshot.phase) {
            TrialPhase.PREPARING -> return
            TrialPhase.PLAYING -> WatchStartResult.Playing
            TrialPhase.PAUSED -> WatchStartResult.Paused
            TrialPhase.HEADPHONES -> WatchStartResult.Headphones
            TrialPhase.FAILED -> WatchStartResult.Failed(snapshot.errorCode)
            TrialPhase.TIMEOUT -> WatchStartResult.Timeout
            TrialPhase.ENDED, TrialPhase.STOPPED -> WatchStartResult.Stopped
            TrialPhase.IDLE, null -> return
        }
        terminal.complete(result)
    }

    // A matched service event can beat a lost or incomplete ACK. Explicit rejection still wins.
    private suspend fun observedOr(fallback: WatchStartResult) =
        if (terminal.isCompleted) terminal.await() else fallback

    suspend fun <T : Any> start(
        current: () -> Boolean,
        connect: suspend () -> T,
        send: suspend (T) -> StartReply
    ): WatchStartResult {
        val controller = withTimeoutOrNull(connectionMs) { connect() } ?: return WatchStartResult.ConnectionTimeout
        currentCoroutineContext().ensureActive()
        if (terminal.isCompleted) return WatchStartResult.Disconnected
        if (!current()) return WatchStartResult.Changed
        val reply = withTimeoutOrNull(replyMs) { send(controller) } ?: return observedOr(WatchStartResult.CommandTimeout)
        when (reply.resultCode) {
            SessionResult.RESULT_SUCCESS -> Unit
            SessionError.ERROR_INVALID_STATE -> return WatchStartResult.Busy
            SessionError.ERROR_PERMISSION_DENIED -> return WatchStartResult.Denied
            SessionError.ERROR_SESSION_DISCONNECTED -> return WatchStartResult.Disconnected
            else -> return WatchStartResult.Rejected
        }
        if (reply.snapshot.attempt != attempt) return WatchStartResult.NoStatus
        if (reply.snapshot.phase == null || reply.snapshot.phase == TrialPhase.IDLE) {
            return observedOr(WatchStartResult.NoStatus)
        }
        observe(reply.snapshot)
        return withTimeoutOrNull(preparationMs) { terminal.await() } ?: WatchStartResult.NoStatus
    }

    private companion object {
        val serial = AtomicLong()
    }
}

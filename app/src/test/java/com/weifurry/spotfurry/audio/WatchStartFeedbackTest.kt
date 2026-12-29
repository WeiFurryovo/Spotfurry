package com.weifurry.spotfurry.audio

import androidx.media3.session.SessionError
import androidx.media3.session.SessionResult
import com.weifurry.spotfurry.playback.WatchStartResult
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class WatchStartFeedbackTest {
    @Test fun dispatchChecksTheLiveOwnerAndIsConsumedOnlyOnce() {
        val delivery = StartDelivery()
        var current = true
        delivery.arm(11L) { current }
        delivery.arm(12L) { true }
        current = false
        assertFalse(delivery.consume(11L))
        current = true
        assertFalse(delivery.consume(11L))
        assertTrue(delivery.consume(12L))
        assertFalse(delivery.consume(12L))
    }

    @Test fun cancelledOrTimedOutCommandCannotBeDeliveredLater() {
        val delivery = StartDelivery()
        delivery.arm(15L) { error("late delivery") }
        delivery.discard(15L)
        assertFalse(delivery.consume(15L))
        assertFalse(delivery.consume(0L))
    }

    private val attempt = WatchStartFeedback()
    private fun snapshot(phase: TrialPhase?, error: Int? = null) = StartSnapshot(attempt.attempt, phase, error)
    private fun reply(snapshot: StartSnapshot) = StartReply(SessionResult.RESULT_SUCCESS, snapshot)

    @Test fun acceptedPreparingDoesNotCompleteUntilSameAttemptReportsPlayback() = runBlocking {
        val task = async(start = CoroutineStart.UNDISPATCHED) {
            attempt.start({ true }, { Unit }) { reply(snapshot(TrialPhase.PREPARING)) }
        }
        assertFalse(task.isCompleted)
        attempt.observe(StartSnapshot(attempt.attempt - 1, TrialPhase.PLAYING))
        attempt.observe(StartSnapshot(attempt.attempt + 1, TrialPhase.FAILED))
        attempt.observe(snapshot(TrialPhase.PREPARING))
        attempt.observe(snapshot(TrialPhase.IDLE))
        attempt.observe(snapshot(null))
        assertFalse(task.isCompleted)
        attempt.observe(snapshot(TrialPhase.PLAYING))
        assertEquals(WatchStartResult.Playing, task.await())
    }

    @Test fun sessionRejectionsWinEvenWhenAnEventArrivesBeforeTheReply() = runBlocking {
        mapOf(
            SessionError.ERROR_PERMISSION_DENIED to WatchStartResult.Denied,
            SessionError.ERROR_BAD_VALUE to WatchStartResult.Rejected,
            SessionError.ERROR_INVALID_STATE to WatchStartResult.Busy,
            SessionError.ERROR_SESSION_DISCONNECTED to WatchStartResult.Disconnected
        ).forEach { (code, expected) ->
            val request = WatchStartFeedback()
            val result = request.start({ true }, { Unit }) {
                val state = StartSnapshot(request.attempt, TrialPhase.PLAYING)
                request.observe(state)
                StartReply(code, state)
            }
            assertEquals(expected, result)
        }
    }

    @Test fun outputRefusalAndOtherServiceTerminalResultsAreNotPlayback() = runBlocking {
        mapOf(
            TrialPhase.HEADPHONES to WatchStartResult.Headphones,
            TrialPhase.FAILED to WatchStartResult.Failed(2001),
            TrialPhase.TIMEOUT to WatchStartResult.Timeout,
            TrialPhase.PAUSED to WatchStartResult.Paused,
            TrialPhase.STOPPED to WatchStartResult.Stopped,
            TrialPhase.ENDED to WatchStartResult.Stopped,
            TrialPhase.IDLE to WatchStartResult.NoStatus,
            null to WatchStartResult.NoStatus
        ).forEach { (phase, expected) ->
            val request = WatchStartFeedback()
            val result = request.start({ true }, { Unit }) { reply(StartSnapshot(request.attempt, phase, 2001)) }
            assertEquals(expected, result)
            assertTrue(result.label.isNotBlank())
        }
    }

    @Test fun failureBeforePreparingAckSurvivesControllerTeardown() = runBlocking {
        val outcome = attempt.start({ true }, { Unit }) {
            attempt.observe(snapshot(TrialPhase.FAILED, 4003))
            attempt.disconnected()
            reply(snapshot(TrialPhase.PREPARING))
        }
        assertEquals(WatchStartResult.Failed(4003), outcome)
        assertTrue(outcome.label.contains("4003"))
    }

    @Test fun matchedStatusSurvivesMissingAckButEmptyExtrasDoNotFinishAnAttempt() = runBlocking {
        val request = WatchStartFeedback(replyMs = 10)
        assertEquals(WatchStartResult.Headphones, request.start({ true }, { Unit }) {
            request.observe(StartSnapshot(request.attempt, TrialPhase.HEADPHONES))
            awaitCancellation()
        })
        assertEquals(WatchStartResult.Playing, attempt.start({ true }, { Unit }) {
            attempt.observe(snapshot(null))
            attempt.observe(snapshot(TrialPhase.PLAYING))
            reply(snapshot(null))
        })
    }

    @Test fun missingAndMismatchedRepliesNeverReportSuccess() = runBlocking {
        assertEquals(WatchStartResult.NoStatus, attempt.start({ true }, { Unit }) {
            reply(StartSnapshot(0, TrialPhase.PLAYING))
        })
    }

    @Test fun lateConnectionCannotStartAChangedSelection() = runBlocking {
        var current = true
        val outcome = attempt.start({ current }, { current = false }) { error("stale command sent") }
        assertEquals(WatchStartResult.Changed, outcome)
    }

    @Test fun disconnectionBeforeSendOrWhilePreparingIsVisible() = runBlocking {
        val first = WatchStartFeedback()
        assertEquals(WatchStartResult.Disconnected, first.start({ true }, { first.disconnected() }) {
            error("cannot send after disconnect")
        })
        val result = async(start = CoroutineStart.UNDISPATCHED) {
            attempt.start({ true }, { Unit }) { reply(snapshot(TrialPhase.PREPARING)) }
        }
        attempt.disconnected()
        assertEquals(WatchStartResult.Disconnected, result.await())
    }

    @Test fun eachStageHasABoundEvenIfTheServiceNeverReplies() = runBlocking {
        val connect = WatchStartFeedback(connectionMs = 10)
        assertEquals(WatchStartResult.ConnectionTimeout, connect.start<Unit>({ true }, { awaitCancellation() }) {
            error("sent after timeout")
        })
        val send = WatchStartFeedback(replyMs = 10)
        assertEquals(WatchStartResult.CommandTimeout, send.start({ true }, { Unit }) { awaitCancellation() })
        val prepare = WatchStartFeedback(preparationMs = 10)
        assertEquals(WatchStartResult.NoStatus, prepare.start({ true }, { Unit }) {
            reply(StartSnapshot(prepare.attempt, TrialPhase.PREPARING))
        })
    }

    @Test fun cancellationBeforeConnectionCannotSendLater() = runBlocking {
        val connected = CompletableDeferred<Unit>()
        var sends = 0
        val task = async(start = CoroutineStart.UNDISPATCHED) {
            attempt.start({ true }, { connected.await() }) { sends++; reply(snapshot(TrialPhase.PLAYING)) }
        }
        task.cancelAndJoin()
        connected.complete(Unit)
        assertTrue(task.isCancelled)
        assertEquals(0, sends)
    }
}

package com.ditchoom.webtransport

import com.ditchoom.outcome.End
import com.ditchoom.outcome.EndCode
import com.ditchoom.outcome.LossKind
import com.ditchoom.outcome.RawCode
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withTimeout
import kotlin.time.Duration

/** Whether a browser stream's read side still reads, or ended as [Ended.end] says; every later read answers that same end. */
internal sealed interface BrowserReadState {
    data object Reading : BrowserReadState

    data class Ended(
        val end: End,
    ) : BrowserReadState
}

/**
 * How a read that was rejected ended: the peer's reset with its code (none when the browser reported none); the session's
 * end when the session ended under it, waited for within [deadline] (a loss when it is not known by then); else a loss.
 * Only a read that completes with `done` is the peer finishing.
 */
@OptIn(ExperimentalCoroutinesApi::class)
internal suspend fun BrowserStreamRejection.toReadEnd(
    sessionEnd: CompletableDeferred<End>,
    deadline: Duration,
): End =
    when (this) {
        is BrowserStreamRejection.PeerAborted -> End.PeerReset(RawCode(errorCode.toLong()))
        BrowserStreamRejection.PeerAbortedWithoutCode -> End.PeerReset(EndCode.None)
        BrowserStreamRejection.SessionEnded ->
            try {
                withTimeout(deadline) { sessionEnd.await() }
            } catch (_: TimeoutCancellationException) {
                End.Lost(LossKind.Other)
            }
        BrowserStreamRejection.NotPeerAbort -> if (sessionEnd.isCompleted) sessionEnd.getCompleted() else End.Lost(LossKind.Other)
    }

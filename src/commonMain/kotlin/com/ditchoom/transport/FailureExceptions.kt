package com.ditchoom.transport

import com.ditchoom.outcome.DeadlinePassed
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import kotlin.time.Duration

/** What a failed read of [deadline] is thrown as, for callers that prefer exceptions to an `Outcome`. */
fun Failure.asReadException(deadline: Duration): SocketException =
    when (this) {
        is DeadlinePassed -> SocketTimeoutException(TimeoutContext.Read(deadline), LocalStall.Unsupported)
        else -> asClosedException()
    }

/** What a failed write of [deadline] is thrown as, for callers that prefer exceptions to an `Outcome`. */
fun Failure.asWriteException(deadline: Duration): SocketException =
    when (this) {
        is DeadlinePassed -> SocketTimeoutException(TimeoutContext.Write(deadline), LocalStall.Unsupported)
        else -> asClosedException()
    }

private fun Failure.asClosedException(): SocketException =
    when (this) {
        End.PeerFinished -> SocketClosedException.EndOfStream("Stream reached end of input")
        is End.PeerReset -> SocketClosedException.ConnectionReset("Stream reset by peer")
        is End -> SocketClosedException.General("The stream ended: $this")
        else -> SocketIOException("The stream failed: $this")
    }

package com.ditchoom.transport

import com.ditchoom.io.LinkFailures
import com.ditchoom.io.LocalStall
import com.ditchoom.io.OurSide
import com.ditchoom.outcome.DeadlinePassed
import com.ditchoom.outcome.End
import com.ditchoom.outcome.EndCode
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.LossKind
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

/** What the socket threw, as the outcome of a read or a send on a link this side keeps as [ourSide]. */
internal fun SocketException.asFailure(ourSide: OurSide): Failure =
    when (this) {
        is SocketTimeoutException -> LinkFailures.deadline
        is LinkLost -> End.Lost(kind)
        is SocketClosedException.EndOfStream -> End.PeerFinished
        is SocketClosedException.ConnectionReset, is SocketClosedException.BrokenPipe -> LinkFailures.peerReset
        is SocketClosedException.EndUnconfirmed -> LinkFailures.unconfirmed
        is SocketConnectionException.NetworkUnreachable, is SocketConnectionException.HostUnreachable -> LinkFailures.networkGone
        else ->
            when (ourSide) {
                OurSide.Closed -> LinkFailures.weClosed
                // Only this side's own teardown throws a close with nothing behind it.
                OurSide.Open -> if (this is SocketClosedException.General && cause == null) LinkFailures.weClosed else LinkFailures.lost
            }
    }

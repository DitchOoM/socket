package com.ditchoom.transport

import com.ditchoom.io.LinkFailures
import com.ditchoom.io.LocalStall
import com.ditchoom.io.OurSide
import com.ditchoom.outcome.DeadlinePassed
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.TransferFailed
import kotlin.time.Duration

/** What a failed read of [deadline] is thrown as, for callers that prefer exceptions to an `Outcome`. */
fun Failure.asReadException(deadline: Duration): TransportException =
    when (this) {
        is DeadlinePassed -> TransportException(TransportFailure.Timeout.Read(deadline, LocalStall.Unsupported))
        else -> asClosedException()
    }

/** What a failed write of [deadline] is thrown as, for callers that prefer exceptions to an `Outcome`. */
fun Failure.asWriteException(deadline: Duration): TransportException =
    when (this) {
        is DeadlinePassed -> TransportException(TransportFailure.Timeout.Write(deadline, LocalStall.Unsupported, bytesTaken))
        else -> asClosedException()
    }

private fun Failure.asClosedException(): TransportException =
    when (this) {
        End.PeerFinished -> TransportException(TransportFailure.Closed.EndOfStream)
        is End.PeerReset -> TransportException(TransportFailure.Closed.ConnectionReset())
        is End -> TransportException(ClosedFault.Answered(this))
        else -> TransportException(IoFault.StreamFailed(this))
    }

/** What the socket threw, as the outcome of a read or a send on a link this side keeps as [ourSide]. */
internal fun TransportException.asFailure(ourSide: OurSide): TransferFailed =
    when (val failure = this.failure) {
        is TransportFailure.Timeout.Write -> if (failure.bytesTaken == 0L) LinkFailures.deadline else DeadlinePassed(failure.bytesTaken)
        is TransportFailure.Timeout -> LinkFailures.deadline
        is TransportFailure.Closed.LinkLost -> End.Lost(failure.why)
        is TransportFailure.Closed.NetworkLost -> failure.asEnd()
        TransportFailure.Closed.EndOfStream -> End.PeerFinished
        is TransportFailure.Closed.ConnectionReset, is TransportFailure.Closed.BrokenPipe -> LinkFailures.peerReset
        ClosedFault.WriteFinished -> End.WeFinished
        TransportFailure.Closed.EndUnconfirmed -> LinkFailures.unconfirmed
        is TransportFailure.Connect.NetworkUnreachable, is TransportFailure.Connect.HostUnreachable -> LinkFailures.networkGone
        // A TLS failure on an open link names the alert the peer sent, so a reconnect or retry reads what it means (see [tlsEnd]).
        is TransportFailure.Tls -> if (ourSide == OurSide.Closed) LinkFailures.weClosed else tlsEnd(failure)
        else ->
            when (ourSide) {
                OurSide.Closed -> LinkFailures.weClosed
                // Only this side's own teardown throws a close with nothing behind it.
                // What is left is what the link itself ends with: lost, with the system's own number behind it.
                OurSide.Open -> if (failure is ClosedFault.Closed && cause == null) LinkFailures.weClosed else linkEnd(this)
            }
    }

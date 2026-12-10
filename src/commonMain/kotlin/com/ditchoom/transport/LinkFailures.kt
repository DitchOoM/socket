package com.ditchoom.transport

import com.ditchoom.outcome.DeadlinePassed
import com.ditchoom.outcome.End
import com.ditchoom.outcome.EndCode
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.LossKind

/** The failures every link shares, made once: answering one allocates nothing. */
@InternalSocketApi
object LinkFailures {
    /** A deadline passed; the bytes that arrived meanwhile, if any, wait for the next read. */
    val deadline = DeadlinePassed(0)
    val peerReset = End.PeerReset(EndCode.None)
    val weClosed = End.WeClosed(EndCode.None)
    val lost = End.Lost(LossKind.Other)
    val unconfirmed = End.Lost(LossKind.EndUnconfirmed)
    val networkGone = End.Lost(LossKind.NetworkGone)

    /** Where a message ends cannot be found, and so not where the next starts. */
    val endless = End.Lost(LossKind.MessageBoundary)

    /** A read loop's idle bound passed. */
    val idle = End.Lost(LossKind.IdleTimeout)
}

/** Whether this side closed the link. */
internal enum class OurSide { Open, Closed }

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

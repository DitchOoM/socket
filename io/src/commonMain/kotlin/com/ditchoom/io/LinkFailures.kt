package com.ditchoom.io

import com.ditchoom.outcome.DeadlinePassed
import com.ditchoom.outcome.End
import com.ditchoom.outcome.EndCode
import com.ditchoom.outcome.LossKind

/** The failures every link shares, made once: answering one allocates nothing. */
@InternalIoApi
object LinkFailures {
    /** A deadline passed; the bytes that arrived meanwhile, if any, wait for the next read. */
    val deadline = DeadlinePassed(0)
    val peerReset = End.PeerReset(EndCode.None)
    val weClosed = End.WeClosed(EndCode.None)
    val lost = End.Lost(LossKind.Other)

    /** The system took the socket from its process: it does not come back, and the owner opens a new one. */
    val takenByOs = End.Lost(LossKind.DestroyedByOs)
    val unconfirmed = End.Lost(LossKind.EndUnconfirmed)
    val networkGone = End.Lost(LossKind.NetworkGone)

    /** Where a message ends cannot be found, and so not where the next starts. */
    val endless = End.Lost(LossKind.MessageBoundary)

    /** A read loop's idle bound passed. */
    val idle = End.Lost(LossKind.IdleTimeout)
}

/** Whether this side closed the link. */
@InternalIoApi
enum class OurSide { Open, Closed }

/** Whether a link's reads saw it end: by the peer's reset, for a half-close that asks before it claims a FIN could go out, or in any way. */
@InternalIoApi
sealed interface LinkLoss {
    /** The reads saw none. */
    data object NotSeen : LinkLoss

    /** The reads saw the link end with [end]. */
    class Seen(
        val end: End,
    ) : LinkLoss
}

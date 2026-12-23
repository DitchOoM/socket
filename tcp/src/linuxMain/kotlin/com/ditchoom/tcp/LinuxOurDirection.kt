package com.ditchoom.tcp

import com.ditchoom.transport.ClosedFault
import com.ditchoom.transport.TransportException
import com.ditchoom.transport.TransportFailure
import platform.posix.EPIPE

/** What a send that [ended] means: after our own FIN an `EPIPE` is [ClosedFault.WriteFinished], any other errno is [mapErrnoToException]'s. */
internal fun OurDirection.sendFailure(
    ended: StreamAnswer.Ended,
    operation: String,
): TransportException =
    if (ended.errno == EPIPE && isEnded()) {
        TransportException(ClosedFault.WriteFinished)
    } else {
        mapErrnoToException(ended.errno, operation)
    }

/** What a receive that [ended] means. */
internal fun receiveFailure(ended: StreamAnswer.Ended): TransportException = mapErrnoToException(ended.errno, "recv")

/** Whether a failure ends the link: a closed one does, but not a write after our own FIN (reads go on). */
internal fun endsTheLink(failure: TransportException): Boolean =
    failure.failure is TransportFailure.Closed && failure.failure !== ClosedFault.WriteFinished

package com.ditchoom.tcp

import com.ditchoom.transport.ClosedFault
import com.ditchoom.transport.TransportException
import com.ditchoom.transport.TransportFailure
import platform.posix.EPIPE

/** What a send's `-errno` means: after our own FIN an `EPIPE` is [ClosedFault.WriteFinished], any other is [mapErrnoToException]'s. */
internal fun OurDirection.sendFailure(
    errorCode: Int,
    operation: String,
): TransportException =
    if (errorCode == EPIPE && isEnded()) {
        TransportException(ClosedFault.WriteFinished)
    } else {
        mapErrnoToException(errorCode, operation)
    }

/** Whether a send that failed with [failure] ends the link: a closed one does, but not a write after our own FIN (reads go on). */
internal fun endsTheLink(failure: TransportException): Boolean =
    failure.failure is TransportFailure.Closed && failure.failure !== ClosedFault.WriteFinished

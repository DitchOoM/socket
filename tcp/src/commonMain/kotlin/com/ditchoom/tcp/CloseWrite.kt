@file:OptIn(InternalSocketApi::class)

package com.ditchoom.tcp

import com.ditchoom.io.Deadline
import com.ditchoom.io.InternalIoApi
import com.ditchoom.outcome.End
import com.ditchoom.outcome.EndCode
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import com.ditchoom.outcome.Rejected
import com.ditchoom.transport.ClosedFault
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.TransportException
import com.ditchoom.transport.linkEnd
import kotlinx.coroutines.CancellationException

/**
 * The body of every engine's `closeWrite()`: waits until every write already made has left (the codec writes a link batches
 * are still owed when `write` returns), then runs [block], which ends our direction (close_notify first under TLS, then a
 * FIN) and throws as a write does when the connection is gone, and answers the outcome. A connection this side closed
 * answers `End.WeClosed`; any other I/O failure ends as a write's does ([linkEnd]); a cancellation is not an outcome.
 */
@OptIn(InternalIoApi::class)
internal suspend inline fun TcpConnection.endingOurDirection(block: () -> Unit): Outcome<Unit> {
    try {
        val owed = scopedSends.flushed(Deadline.UntilClosed)
        if (owed is Failure) return Outcome.failed(owed)
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Throwable) {
        return Outcome.failed(closeWriteEnd(e))
    }
    return Outcome.ok(Unit)
}

internal fun closeWriteEnd(e: Throwable): End =
    if (e is TransportException && e.failure is ClosedFault) End.WeClosed(EndCode.None) else linkEnd(e)

/**
 * `closeWrite()` on a connection whose platform cannot put a FIN on the wire while reads stay open: Network.framework under
 * TLS completes the final send and sends nothing, neither close_notify nor a FIN (measured, see `NWSocketWrapper`). Nothing was
 * sent; the direction is still open, and ends only when the connection does ([TcpConnection.close] or [TcpConnection.abort]).
 */
internal object HalfCloseNotOnTheWire : Rejected {
    override fun toString(): String = "Failure/Rejected/Tcp/HalfCloseNotOnTheWire"
}

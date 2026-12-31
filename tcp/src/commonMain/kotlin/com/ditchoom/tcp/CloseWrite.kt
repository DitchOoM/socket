@file:OptIn(InternalSocketApi::class)

package com.ditchoom.tcp

import com.ditchoom.io.ChunkedReads
import com.ditchoom.io.Deadline
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.LinkLoss
import com.ditchoom.io.chunk.PackingWriter
import com.ditchoom.io.within
import com.ditchoom.outcome.End
import com.ditchoom.outcome.EndCode
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.FailureKind
import com.ditchoom.outcome.Outcome
import com.ditchoom.outcome.ProtocolAuthor
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.transport.ClosedFault
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.TransportException
import com.ditchoom.transport.linkEnd
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlin.time.Duration

/**
 * The body of every engine's `closeWrite()`: waits until every write already made has left ([writesLeft]), then runs [block], which ends our direction
 * (close_notify first under TLS, then a FIN) and throws as a write does when the connection is gone, and answers the outcome. A write
 * may still wait after its caller is gone: a message is in the link's queue when `queue` returns ([com.ditchoom.io.ScopedSends.flushed]), and one
 * that was cancelled with a part out goes on from a copy in the engine's own queue ([writesLeft]). A connection this side closed answers
 * `End.WeClosed`; any other I/O failure ends as a write's does ([linkEnd]); a cancellation is not an outcome.
 */
@OptIn(InternalIoApi::class)
internal suspend inline fun TcpConnection.endingOurDirection(
    writesLeft: () -> Unit,
    block: () -> Unit,
): Outcome<Unit, Failure> {
    try {
        val owed = scopedSends.flushed(Deadline.UntilClosed)
        if (owed is Failure) return Outcome.failed(owed)
        writesLeft()
        // Some platforms accept a FIN on a connection the peer reset: the answer is what ended it, whatever the platform says.
        val lost = lossSeenByReads()
        if (lost is LinkLoss.Seen) return Outcome.failed(lost.end)
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Throwable) {
        return Outcome.failed(closeWriteEnd(e))
    }
    return Outcome.ok(Unit)
}

/** The end of this link's plain writes, for `closeWrite`: once the ones before are over it takes no more, so the FIN follows whole messages only. */
@OptIn(InternalIoApi::class)
internal suspend fun PackingWriter.endWrites() = endAfterWrites(TransportException(ClosedFault.WriteFinished))

/**
 * For a graceful close: the link takes no more plain writes, those with nothing out fail, and this waits until the message with a part out is
 * out whole. One that is not within [limit] (the goodbye's, on [clock]), or whose wait is cancelled, is cut: [cut] resets the connection,
 * since a FIN would tell the peer that the part is all.
 */
@OptIn(InternalIoApi::class, ExperimentalSansIoApi::class)
internal suspend fun PackingWriter.finishWithin(
    limit: Duration,
    clock: Clock,
    cut: () -> Unit,
) {
    val gone = CompletableDeferred<Unit>()
    finish(TransportException(ClosedFault.Closed)) { gone.complete(Unit) }
    try {
        if (!gone.isCompleted) clock.within(limit, { }) { gone.await() }
    } finally {
        if (!gone.isCompleted) cut()
    }
}

/**
 * What a throw from the half-close came to. A closed connection is ours ([End.WeClosed]) only when this side closed it: one the
 * reads already saw lost (platforms close it themselves then) ended with the peer's reset, which is what is answered.
 */
@OptIn(InternalIoApi::class)
internal fun TcpConnection.closeWriteEnd(e: Throwable): End =
    if (e is TransportException && e.failure is ClosedFault) {
        when (val lost = lossSeenByReads()) {
            is LinkLoss.Seen -> lost.end
            LinkLoss.NotSeen -> End.WeClosed(EndCode.None)
        }
    } else {
        linkEnd(e)
    }

@OptIn(InternalIoApi::class)
private fun TcpConnection.lossSeenByReads(): LinkLoss {
    val reads = scopedReads
    return if (reads is ChunkedReads) reads.lossSeen() else LinkLoss.NotSeen
}

/**
 * `closeWrite()` on a connection whose platform cannot put a FIN on the wire while reads stay open: Network.framework under
 * TLS completes the final send and sends nothing, neither close_notify nor a FIN (measured, see `NWSocketWrapper`). Nothing was
 * sent; the direction is still open, and ends only when the connection does ([TcpConnection.close] or [TcpConnection.abort]).
 */
@OptIn(ProtocolAuthor::class)
object HalfCloseNotOnTheWire : Failure {
    override val kind: FailureKind get() = FailureKind.wrongCall

    override fun toString(): String = "Failure/Tcp/HalfCloseNotOnTheWire"
}

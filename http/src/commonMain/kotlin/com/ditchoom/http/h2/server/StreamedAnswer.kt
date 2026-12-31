@file:OptIn(com.ditchoom.io.InternalIoApi::class)
@file:MustUseReturnValues

package com.ditchoom.http.h2.server

import com.ditchoom.http.ExperimentalHttpApi
import com.ditchoom.http.InternalHttpApi
import com.ditchoom.http.Responded
import com.ditchoom.http.h2.H2StreamCode
import com.ditchoom.io.Deadline
import com.ditchoom.io.ExperimentalIoApi
import com.ditchoom.io.ScopedReads
import com.ditchoom.io.ScopedSends
import com.ditchoom.outcome.Outcome
import com.ditchoom.outcome.TransferFailed
import kotlin.time.Duration

/** What [Http2ServerExchange.answerStreaming] came to: the stream is the caller's now, or the exchange was answered already. */
@InternalHttpApi
@ExperimentalHttpApi
@ExperimentalIoApi
public sealed interface StreamedAnswer {
    /** The head was handed to the connection; [stream] carries the request's content in and the response's content out. */
    public class Begun internal constructor(
        public val stream: ServedStream,
    ) : StreamedAnswer

    /** The handler had answered before: nothing was written, [first] is how that answer ended. */
    public class Already internal constructor(
        public val first: Responded,
    ) : StreamedAnswer
}

/**
 * One server stream whose answer is open: the request's content is read in place and the response's content is lent as it is written, as
 * for a handler's own `respond`, but neither ends by itself. [reset] ends both directions (RFC 9113 sections 5.1 and 6.4).
 */
@InternalHttpApi
@ExperimentalHttpApi
@ExperimentalIoApi
public class ServedStream internal constructor(
    private val lane: ServerLane,
) {
    public val readPolicy: Deadline get() = lane.core.options.readPolicy
    public val writePolicy: Deadline get() = lane.core.options.writePolicy
    public val scopedReads: ScopedReads get() = lane.reads
    public val scopedSends: ScopedSends get() = lane.sends

    /** END_STREAM on the response, after everything written. */
    public suspend fun closeWrite(): Outcome<Unit, TransferFailed> = lane.pipe.closeWrite()

    /** RST_STREAM([code]): both directions end. Never suspends; the first end wins. */
    public fun reset(code: H2StreamCode): Unit = lane.askReset(code.code)

    /** Waits until the peer's direction is over, or [bound] has passed: whether it is. */
    public suspend fun awaitPeerEnd(bound: Duration): Boolean = lane.pipe.awaitReadsOver(bound)

    /** The reader leaves: what is unread is closed. */
    public fun leave(): Unit = lane.pipe.leave()

    /** How the stream ended, once it did. */
    public suspend fun ended(): Responded = lane.responded.await()
}

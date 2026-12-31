@file:OptIn(InternalSocketApi::class, InternalIoApi::class, ExperimentalSansIoApi::class)

package com.ditchoom.http.h3

import com.ditchoom.buffer.codec.Encoder
import com.ditchoom.io.Deadline
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.ScopedReads
import com.ditchoom.outcome.Outcome
import com.ditchoom.outcome.TransferFailed
import com.ditchoom.outcome.TrySendFailed
import com.ditchoom.quic.QuicAppErrorCode
import com.ditchoom.quic.QuicReadSeam
import com.ditchoom.quic.QuicReceiveStream
import com.ditchoom.quic.QuicSendSeam
import com.ditchoom.quic.QuicSendStream
import com.ditchoom.quic.QuicSends
import com.ditchoom.quic.SendEnd
import com.ditchoom.quic.StreamPriority
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Nanos
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.ScopedReads
import kotlinx.coroutines.awaitCancellation

/** A fake sending direction that HTTP/3 reaches through its seam alone. */
internal abstract class SeamSendStream :
    QuicSendStream,
    QuicSendSeam {
    override val seam: QuicSendSeam get() = this

    override val scopedSends: QuicSends get() = throw UnsupportedOperationException()

    override fun <T> trySend(
        value: T,
        encoder: Encoder<T>,
        end: SendEnd,
    ): Outcome<Unit, TrySendFailed> = throw UnsupportedOperationException()

    override suspend fun awaitRoom(policy: Deadline): Outcome<Unit, TransferFailed> = throw UnsupportedOperationException()

    override suspend fun closeWrite(): Outcome<Unit, TransferFailed> = throw UnsupportedOperationException()

    override fun tryFinish(): Outcome<Unit, TrySendFailed> = throw UnsupportedOperationException()

    override fun reprioritize(priority: StreamPriority) = Unit

    override fun resetUnfinished(code: QuicAppErrorCode) = reset(code)

    /** No caller of a fake shares its thread with others that wait for a turn. */
    override fun turnDue(): Boolean = false

    override suspend fun giveTurn() = Unit

    /** What this stream takes, it takes for the peer: nothing waits in a queue of its own. */
    override fun whenNothingWent(then: () -> Unit) = Unit
}

/** A fake receiving direction that HTTP/3 reaches through its seam alone. */
internal abstract class SeamReceiveStream :
    QuicReceiveStream,
    QuicReadSeam {
    override val seam: QuicReadSeam get() = this

    override val scopedReads: ScopedReads get() = throw UnsupportedOperationException()

    override val clock: Clock get() = StillClock
}

/** A clock on which no time passes. */
internal object StillClock : Clock {
    override fun now(): Nanos = Nanos(1)

    override suspend fun sleepUntil(time: Nanos) = awaitCancellation()
}

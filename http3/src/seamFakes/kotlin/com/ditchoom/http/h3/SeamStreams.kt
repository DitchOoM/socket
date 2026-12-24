@file:OptIn(InternalSocketApi::class, InternalIoApi::class)

package com.ditchoom.http.h3

import com.ditchoom.buffer.codec.Encoder
import com.ditchoom.io.Deadline
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.ScopedReads
import com.ditchoom.outcome.Outcome
import com.ditchoom.quic.QuicAppErrorCode
import com.ditchoom.quic.QuicReadSeam
import com.ditchoom.quic.QuicReceiveStream
import com.ditchoom.quic.QuicSendSeam
import com.ditchoom.quic.QuicSendStream
import com.ditchoom.quic.QuicSends
import com.ditchoom.quic.SendEnd
import com.ditchoom.quic.StreamPriority
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.ScopedReads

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
    ): Outcome<Unit> = throw UnsupportedOperationException()

    override suspend fun awaitRoom(policy: Deadline): Outcome<Unit> = throw UnsupportedOperationException()

    override suspend fun closeWrite(): Outcome<Unit> = throw UnsupportedOperationException()

    override fun tryFinish(): Outcome<Unit> = throw UnsupportedOperationException()

    override fun reprioritize(priority: StreamPriority) = Unit

    override fun resetUnfinished(code: QuicAppErrorCode) = reset(code)

    /** What this stream takes, it takes for the peer: nothing waits in a queue of its own. */
    override fun whenNothingWent(then: () -> Unit) = Unit
}

/** A fake receiving direction that HTTP/3 reaches through its seam alone. */
internal abstract class SeamReceiveStream :
    QuicReceiveStream,
    QuicReadSeam {
    override val seam: QuicReadSeam get() = this

    override val scopedReads: ScopedReads get() = throw UnsupportedOperationException()
}

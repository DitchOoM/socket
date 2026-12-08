@file:OptIn(InternalSocketApi::class)

package com.ditchoom.socket.http3

import com.ditchoom.buffer.codec.Encoder
import com.ditchoom.buffer.flow.WritePolicy
import com.ditchoom.outcome.Outcome
import com.ditchoom.socket.InternalSocketApi
import com.ditchoom.socket.ScopedReads
import com.ditchoom.socket.quic.QuicReadSeam
import com.ditchoom.socket.quic.QuicReceiveStream
import com.ditchoom.socket.quic.QuicSendSeam
import com.ditchoom.socket.quic.QuicSendStream
import com.ditchoom.socket.quic.QuicSends
import com.ditchoom.socket.quic.SendEnd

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

    override suspend fun awaitRoom(policy: WritePolicy): Outcome<Unit> = throw UnsupportedOperationException()

    override suspend fun finish(): Outcome<Unit> = throw UnsupportedOperationException()

    override fun tryFinish(): Outcome<Unit> = throw UnsupportedOperationException()
}

/** A fake receiving direction that HTTP/3 reaches through its seam alone. */
internal abstract class SeamReceiveStream :
    QuicReceiveStream,
    QuicReadSeam {
    override val seam: QuicReadSeam get() = this

    override val scopedReads: ScopedReads get() = throw UnsupportedOperationException()
}

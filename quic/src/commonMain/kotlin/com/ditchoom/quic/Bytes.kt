@file:MustUseReturnValues

package com.ditchoom.quic

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.codec.EncodeContext
import com.ditchoom.outcome.Outcome
import com.ditchoom.outcome.TrySendFailed

/**
 * Raw bytes as a value: a [ReadBuffer]'s remaining bytes, copied as they are. The source is read in place and never
 * moved, so one buffer may be sent by several callers at once. Its size is stated, as [SizedEncoder.encodedBytes].
 */
@InternalQuicApi
object Bytes : SizedEncoder<ReadBuffer> {
    override fun encode(
        buffer: WriteBuffer,
        value: ReadBuffer,
        context: EncodeContext,
    ) = buffer.write(value, value.position(), value.remaining())

    override fun encodedBytes(
        value: ReadBuffer,
        context: EncodeContext,
    ): Int = value.remaining()

    override fun sizeHint(
        value: ReadBuffer,
        context: EncodeContext,
    ): Int = value.remaining()
}

/**
 * Queues all of [bytes] or none, and returns at once: [QuicSendStream.trySend] of [bytes] with [Bytes]. [bytes] are read
 * in place and never moved. Past the bytes one value may take it is [com.ditchoom.outcome.TooLarge]: `send` takes any
 * length, in pieces.
 */
fun QuicSendStream.trySend(
    bytes: ReadBuffer,
    end: SendEnd = SendEnd.More,
): Outcome<Unit, TrySendFailed> = trySend(bytes, Bytes, end)

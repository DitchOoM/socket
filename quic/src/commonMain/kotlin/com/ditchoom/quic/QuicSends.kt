@file:OptIn(InternalSocketApi::class, com.ditchoom.io.InternalIoApi::class)
@file:MustUseReturnValues

package com.ditchoom.quic

import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.codec.Encoder
import com.ditchoom.io.Deadline
import com.ditchoom.io.ScopedSends
import com.ditchoom.io.transferFailed
import com.ditchoom.io.writeFailed
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import com.ditchoom.outcome.TransferFailed
import com.ditchoom.outcome.WriteFailed
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.ScopedSends

/** A QUIC stream's scoped sends: those of every link, each with a [SendEnd]. */
@InternalSocketApi
abstract class QuicSends : ScopedSends() {
    /** Sends [bytes] now: [Unit], the [Failure] why not, or what [sendWaiting] goes on with, which must then be called. */
    abstract fun sendNow(
        bytes: ReadBuffer,
        end: SendEnd,
    ): Any

    abstract suspend fun sendWaiting(
        now: Any,
        bytes: ReadBuffer,
        end: SendEnd,
        policy: Deadline,
    ): Any

    /** Encodes [value] into the stream's queue now: [Unit], the [Failure] why not, or another value, after which [valueWaiting]. */
    abstract fun <T> valueNow(
        value: T,
        encoder: Encoder<T>,
        end: SendEnd,
    ): Any

    abstract suspend fun <T> valueWaiting(
        value: T,
        encoder: Encoder<T>,
        end: SendEnd,
        policy: Deadline,
    ): Any

    final override fun sendNow(
        bytes: ReadBuffer,
        policy: Deadline,
    ): Any = sendNow(bytes, SendEnd.More)

    final override suspend fun sendWaiting(
        now: Any,
        bytes: ReadBuffer,
        policy: Deadline,
    ): Any = sendWaiting(now, bytes, SendEnd.More, policy)

    final override fun <T> valueNow(
        value: T,
        encoder: Encoder<T>,
    ): Any = valueNow(value, encoder, SendEnd.More)

    final override suspend fun <T> valueWaiting(
        value: T,
        encoder: Encoder<T>,
        policy: Deadline,
    ): Any = valueWaiting(value, encoder, SendEnd.More, policy)

    /** Never called: a stream encodes into its own queue. */
    final override fun sendDone(bytes: PlatformBuffer) = Unit
}

/**
 * [send][com.ditchoom.io.send], saying whether the stream finishes after [bytes]: with [SendEnd.Finish] our FIN is in their last packet.
 * [bytes] are borrowed as [com.ditchoom.io.write] borrows them: copied into the stream's queue, never freed or kept, and still the caller's
 * when the answer is a failure or the caller was cancelled.
 */
suspend inline fun QuicSendStream.write(
    bytes: ReadBuffer,
    end: SendEnd,
    policy: Deadline = writePolicy,
): Outcome<Unit, TransferFailed> {
    val sends = scopedSends
    var sent = sends.sendNow(bytes, end)
    if (sent !== Unit && sent !is Failure) sent = sends.sendWaiting(sent, bytes, end, policy)
    if (sends.turnDue()) sends.giveTurn()
    return if (sent is Failure) Outcome.failed(transferFailed(sent)) else Outcome.Ok
}

/** [value] as [encoder] writes it, sent as [send] sends bytes. A value over 1 MiB is [com.ditchoom.outcome.TooLarge]. */
suspend inline fun <T> QuicSendStream.write(
    value: T,
    encoder: Encoder<T>,
    end: SendEnd,
    policy: Deadline = writePolicy,
): Outcome<Unit, WriteFailed> {
    val sends = scopedSends
    var sent = sends.valueNow(value, encoder, end)
    if (sent !== Unit && sent !is Failure) sent = sends.valueWaiting(value, encoder, end, policy)
    if (sends.turnDue()) sends.giveTurn()
    return if (sent is Failure) Outcome.failed(writeFailed(sent)) else Outcome.Ok
}

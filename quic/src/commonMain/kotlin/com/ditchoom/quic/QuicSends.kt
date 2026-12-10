@file:OptIn(InternalSocketApi::class)

package com.ditchoom.quic

import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.codec.Encoder
import com.ditchoom.buffer.flow.WritePolicy
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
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
        policy: WritePolicy,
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
        policy: WritePolicy,
    ): Any

    final override fun sendNow(
        bytes: ReadBuffer,
        policy: WritePolicy,
    ): Any = sendNow(bytes, SendEnd.More)

    final override suspend fun sendWaiting(
        now: Any,
        bytes: ReadBuffer,
        policy: WritePolicy,
    ): Any = sendWaiting(now, bytes, SendEnd.More, policy)

    final override fun <T> valueNow(
        value: T,
        encoder: Encoder<T>,
    ): Any = valueNow(value, encoder, SendEnd.More)

    final override suspend fun <T> valueWaiting(
        value: T,
        encoder: Encoder<T>,
        policy: WritePolicy,
    ): Any = valueWaiting(value, encoder, SendEnd.More, policy)

    /** Never called: a stream encodes into its own queue. */
    final override fun sendDone(bytes: PlatformBuffer) = Unit
}

/** [send][com.ditchoom.transport.send], saying whether the stream finishes after [bytes]: with [SendEnd.Finish] our FIN is in their last packet. */
suspend inline fun QuicSendStream.send(
    bytes: ReadBuffer,
    end: SendEnd,
    policy: WritePolicy = writePolicy,
): Outcome<Unit> {
    val sends = scopedSends
    var sent = sends.sendNow(bytes, end)
    if (sent !== Unit && sent !is Failure) sent = sends.sendWaiting(sent, bytes, end, policy)
    return if (sent is Failure) Outcome.failed(sent) else Outcome.Ok
}

/** [value] as [encoder] writes it, sent as [send] sends bytes. A value over 1 MiB is [com.ditchoom.outcome.TooLarge]. */
suspend inline fun <T> QuicSendStream.send(
    value: T,
    encoder: Encoder<T>,
    end: SendEnd,
    policy: WritePolicy = writePolicy,
): Outcome<Unit> {
    val sends = scopedSends
    var sent = sends.valueNow(value, encoder, end)
    if (sent !== Unit && sent !is Failure) sent = sends.valueWaiting(value, encoder, end, policy)
    return if (sent is Failure) Outcome.failed(sent) else Outcome.Ok
}

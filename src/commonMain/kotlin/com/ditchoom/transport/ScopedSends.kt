package com.ditchoom.transport

import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.codec.Encoder
import com.ditchoom.buffer.flow.WritePolicy
import com.ditchoom.outcome.Failure

/**
 * A link's scoped sends: what the [ByteOut] verbs are inlined over. As [ScopedReads], a send the link takes at once makes
 * no call that suspends, and so allocates nothing.
 */
@InternalSocketApi
abstract class ScopedSends protected constructor() {
    /** Sends [bytes] now: [Unit], the [Failure] why not, or what [sendWaiting] goes on with, which must then be called. */
    abstract fun sendNow(
        bytes: ReadBuffer,
        policy: WritePolicy,
    ): Any

    /** After [sendNow] answered neither: the rest of it, waiting as [policy] allows. */
    abstract suspend fun sendWaiting(
        now: Any,
        bytes: ReadBuffer,
        policy: WritePolicy,
    ): Any

    /**
     * [value] for a link that encodes it in a buffer: a [PlatformBuffer] to send, which [sendDone] takes back. A link that
     * encodes into its own queue answers [Unit] or the [Failure] why not, or what [valueWaiting] goes on with.
     */
    abstract fun <T> valueNow(
        value: T,
        encoder: Encoder<T>,
    ): Any

    /** After [valueNow] answered none of the three: the rest of it, waiting as [policy] allows. */
    abstract suspend fun <T> valueWaiting(
        value: T,
        encoder: Encoder<T>,
        policy: WritePolicy,
    ): Any

    /** The send of [bytes] answered [Unit]: nothing reads them any more. After any other answer the link may still, so they are left to the collector. */
    abstract fun sendDone(bytes: PlatformBuffer)
}

package com.ditchoom.io

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.codec.Codec
import com.ditchoom.buffer.codec.Encoder
import com.ditchoom.buffer.pool.ByteSegments
import com.ditchoom.buffer.pool.ChainedWriteBuffer
import com.ditchoom.io.chunk.NotNow
import com.ditchoom.io.chunk.Staging
import com.ditchoom.outcome.Failure
import kotlin.coroutines.CoroutineContext

/**
 * A link's scoped sends: what the [ByteOut] verbs are inlined over. As [ScopedReads], a send the link takes at once makes
 * no call that suspends, and so allocates nothing.
 */
@InternalIoApi
abstract class ScopedSends protected constructor() {
    /** Where this link's writes are built and its values encoded: the link's own memory ([ByteOut.memory]). */
    abstract val memory: BufferFactory

    /**
     * A chain to build one write in, over the link's [memory], for [ByteOut.write] with a builder: sealed, its runs are
     * handed over to the link as they are, so the bytes are written where they were built.
     */
    open fun chain(): ChainedWriteBuffer = builds.chain()

    // Made at the first builder write: a link that never builds one holds nothing for it.
    private val builds by lazy(LazyThreadSafetyMode.PUBLICATION) { Staging(memory) }

    /** Sends [bytes] now: [Unit], the [Failure] why not, or what [sendWaiting] goes on with, which must then be called. */
    abstract fun sendNow(
        bytes: ReadBuffer,
        policy: Deadline,
    ): Any

    /**
     * Sends run [run] of [segments], which [bytes] views and the caller is about to close: as [sendNow], and a link that can use
     * the run's memory as it is (a queue that sends from where the bytes lie) keeps it, so nothing is copied; what it answers is
     * [sendNow]'s, and then [sendWaiting]. The default sends [bytes].
     */
    open fun sendRunNow(
        segments: ByteSegments,
        run: Int,
        bytes: ReadBuffer,
        policy: Deadline,
    ): Any = sendNow(bytes, policy)

    /** After [sendNow] answered neither: the rest of it, waiting as [policy] allows. */
    abstract suspend fun sendWaiting(
        now: Any,
        bytes: ReadBuffer,
        policy: Deadline,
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
        policy: Deadline,
    ): Any

    /** The send of [bytes] answered [Unit]: nothing reads them any more. After any other answer the link may still, so they are left to the collector. */
    abstract fun sendDone(bytes: PlatformBuffer)

    /**
     * Appends [value] as [codec] encodes it to what the link owes the peer, to leave with the rest in one gather when the
     * caller's dispatcher has run what it held: [Unit] once appended, the [Failure] why not, or [NotNow] with nothing taken
     * (then [appendWaiting]). A link that does not batch always answers [NotNow].
     */
    open fun <T> appendNow(
        codec: Codec<T>,
        value: T,
        context: CoroutineContext,
    ): Any = NotNow

    /** After [appendNow] answered [NotNow]: the write as [valueNow] and the sends do it, one message at a time, for a link that does not batch. */
    open suspend fun <T> appendWaiting(
        codec: Codec<T>,
        value: T,
        policy: Deadline,
        context: CoroutineContext,
    ): Any {
        val bytes = valueNow(value, codec)
        if (bytes is PlatformBuffer) {
            var sent = sendNow(bytes, policy)
            if (sent !== Unit && sent !is Failure) sent = sendWaiting(sent, bytes, policy)
            if (sent === Unit) sendDone(bytes)
            return sent
        }
        return if (bytes === Unit || bytes is Failure) bytes else valueWaiting(value, codec, policy)
    }

    /**
     * The link's close: when codec writes are still owed, true, and [then] closes the link once they have left (or failed, or
     * [policy]'s bound passed) in the background, so the caller's close returns at once; false when nothing is owed, and the
     * caller closes now. A second call is false. A link that does not batch is always false.
     */
    open fun closeAfterFlush(
        policy: Deadline,
        then: suspend () -> Unit,
    ): Boolean = false

    /** Waits until every appended message has left, or the [Failure] one met; [Unit] at once for a link that does not batch. */
    open suspend fun flushed(policy: Deadline): Any = Unit
}

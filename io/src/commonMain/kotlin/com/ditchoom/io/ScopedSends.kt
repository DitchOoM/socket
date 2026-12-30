package com.ditchoom.io

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.codec.Codec
import com.ditchoom.buffer.codec.Encoder
import com.ditchoom.buffer.pool.ByteSegments
import com.ditchoom.buffer.pool.ChainedWriteBuffer
import com.ditchoom.io.chunk.NotNow
import com.ditchoom.outcome.Failure
import kotlin.coroutines.CoroutineContext

/**
 * A link's scoped sends: what the [ByteOut] verbs are inlined over. As [ScopedReads], a send the link takes at once makes
 * no call that suspends, and so allocates nothing.
 *
 * The memory a write is built or encoded in (`write { }`, `write(segments)`, `write(value, encoder)`) belongs to the library,
 * which gives it back in every case: sent, failed, past its deadline, cancelled, or when the encoder threw.
 */
@InternalIoApi
abstract class ScopedSends protected constructor() {
    /** Where this link's writes are built and its values encoded: the link's own memory ([ByteOut.memory]). */
    abstract val memory: BufferFactory

    /**
     * A chain to build one write in, over the link's [memory], for [ByteOut.write] with a builder: sealed, its runs are
     * handed over to the link as they are, so the bytes are written where they were built. A link answers it from memory it
     * already holds ([com.ditchoom.io.chunk.Staging]), not from a field of its own: a field is paid by every stream.
     */
    abstract fun chain(): ChainedWriteBuffer

    /**
     * The write built in a [chain] is over, whether it was sent, failed or was abandoned: its runs are back where they came
     * from. A link whose memory ends with it frees what those runs left idle; the default has nothing to do.
     */
    open fun chainDone() {}

    /**
     * One more message was sent: whether the others on the caller's thread run now, for which the verb calls [giveTurn]. Every message counts
     * ([com.ditchoom.io.chunk.InlineRun]). It was taken whole, so a cancellation met there leaves the link as it is; and it has its place, so
     * no send of the others passes it. Only a verb calls these two: below it nothing can give a turn, so none falls inside a message.
     */
    abstract fun turnDue(): Boolean

    abstract suspend fun giveTurn()

    /** Sends [bytes] now: [Unit], the [Failure] why not, or what [sendWaiting] goes on with, which must then be called. */
    abstract fun sendNow(
        bytes: ReadBuffer,
        policy: Deadline,
    ): Any

    /**
     * Sends the only run of [segments], which [bytes] views and the caller is about to close: as [sendNow], and a link that can use
     * the run's memory as it is (a queue that sends from where the bytes lie) keeps it, so nothing is copied; what it answers is
     * [sendNow]'s, and then [sendWaiting]. The default sends [bytes].
     */
    open fun sendRunNow(
        segments: ByteSegments,
        run: Int,
        bytes: ReadBuffer,
        policy: Deadline,
    ): Any = sendNow(bytes, policy)

    /**
     * Sends all runs of [segments], two or more, as the ONE message they are: no other write's bytes and no finish between them, and a caller
     * that leaves part way leaves no part behind that a clean end could follow. [Unit], the [Failure] why not, or what [sendRunsWaiting] goes
     * on with, which must then be called. The default takes nothing.
     */
    open fun sendRunsNow(
        segments: ByteSegments,
        policy: Deadline,
    ): Any = NotNow

    /** After [sendRunsNow] answered neither: the rest of it, waiting as [policy] allows, for the turn too. */
    abstract suspend fun sendRunsWaiting(
        now: Any,
        segments: ByteSegments,
        policy: Deadline,
    ): Any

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

    /**
     * The send of [bytes] is over, whatever it answered and also when it threw or its caller was cancelled: the link stopped
     * reading them when [sendNow] or [sendWaiting] returned or threw (a send borrows its bytes until then, as [ByteOut.write]
     * says), so the memory [valueNow] took goes back, once.
     */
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

    /** After [appendNow] answered [NotNow]: the send as [valueNow] and the sends do it, one message at a time, for a link that does not batch. */
    open suspend fun <T> appendWaiting(
        codec: Codec<T>,
        value: T,
        policy: Deadline,
        context: CoroutineContext,
    ): Any = sendUnqueued(codec, value, policy)

    /** [value] sent as a write sends it, in place of a queue the link has not. */
    protected suspend fun <T> sendUnqueued(
        codec: Codec<T>,
        value: T,
        policy: Deadline,
    ): Any {
        val bytes = valueNow(value, codec)
        if (bytes is PlatformBuffer) {
            try {
                var sent = sendNow(bytes, policy)
                if (sent !== Unit && sent !is Failure) sent = sendWaiting(sent, bytes, policy)
                return sent
            } finally {
                sendDone(bytes)
            }
        }
        return if (bytes === Unit || bytes is Failure) bytes else valueWaiting(value, codec, policy)
    }

    /**
     * The link's close: when queued messages ([queue]) are still owed, true, and [then] closes the link once they have left (or failed, or
     * [policy]'s bound passed) in the background, so the caller's close returns at once; false when nothing is owed, and the
     * caller closes now. A second call is false. A link that does not batch is always false. [owed] runs once, before the
     * background close can start, and only when the answer is true.
     */
    open fun closeAfterFlush(
        policy: Deadline,
        owed: () -> Unit = {},
        then: suspend () -> Unit,
    ): Boolean = false

    /** Bytes of queued messages that have not been handed to the link yet (queued or being written now): 0 for a link that does not batch. */
    open fun owedBytes(): Long = 0L

    /** The link is over: the memory this link's sends keep for reuse goes back to the factory it came from. Safe to call again. */
    open fun close() = Unit

    /** Waits until every appended message has left, or the [Failure] one met; [Unit] at once for a link that does not batch. */
    open suspend fun flushed(policy: Deadline): Any = Unit // bound not used: nothing is owed
}

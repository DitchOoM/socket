@file:OptIn(com.ditchoom.io.InternalIoApi::class)

package com.ditchoom.io.pipe

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.codec.Codec
import com.ditchoom.buffer.codec.Encoder
import com.ditchoom.buffer.pool.ByteSegments
import com.ditchoom.buffer.pool.ChainedWriteBuffer
import com.ditchoom.io.Deadline
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.OneByOneSends
import com.ditchoom.io.ScopedSends
import com.ditchoom.io.chunk.NotNow
import com.ditchoom.outcome.Outcome
import com.ditchoom.outcome.TransferFailed
import kotlin.coroutines.CoroutineContext

/**
 * The sends of a tunnel's stream: a plain write takes the pipe's turn with no lock and no waiter queue ([TunnelPipe.writeNow]), and
 * when the lane lets go of the bytes at once it never suspends; when the lane has not yet, the one suspension of the write is the
 * wait for it ([TunnelPipe.lentWrite]). Everything else (a bound, a second writer, staged and queued ones) is [slow], the chunked
 * sends over the pipe's turn-taking write, so order and memory are as every link's.
 */
@InternalIoApi
class TunnelSends internal constructor(
    private val pipe: TunnelPipe,
    private val slow: OneByOneSends,
) : ScopedSends() {
    override val memory: BufferFactory get() = slow.memory

    override fun chain(): ChainedWriteBuffer = slow.chain()

    override fun chainDone() = slow.chainDone()

    override fun turnDue(): Boolean = slow.turnDue()

    override suspend fun giveTurn() = slow.giveTurn()

    override fun sendNow(
        bytes: ReadBuffer,
        policy: Deadline,
    ): Any =
        when {
            !slow.allQueuedWent() -> NotNow // what was queued before this one leaves first, or [sendWaiting] says why it never will
            !bytes.hasRemaining() -> Unit
            policy == Deadline.UntilClosed -> pipe.writeNow(bytes)
            else -> NotNow
        }

    override suspend fun sendRunsWaiting(
        now: Any,
        segments: ByteSegments,
        policy: Deadline,
    ): Any = slow.sendRunsWaiting(now, segments, policy)

    override suspend fun sendWaiting(
        now: Any,
        bytes: ReadBuffer,
        policy: Deadline,
    ): Any = if (now === NotNow) slow.sendWaiting(now, bytes, policy) else pipe.lentWrite(bytes)

    /** [OneByOneSends.finishing], for the pipe's finish. */
    internal suspend fun finishing(finish: suspend () -> Outcome<Unit, TransferFailed>): Outcome<Unit, TransferFailed> =
        slow.finishingTransfer(finish)

    override fun <T> valueNow(
        value: T,
        encoder: Encoder<T>,
    ): Any = slow.valueNow(value, encoder)

    override suspend fun <T> valueWaiting(
        value: T,
        encoder: Encoder<T>,
        policy: Deadline,
    ): Any = slow.valueWaiting(value, encoder, policy)

    override fun sendDone(bytes: PlatformBuffer) = slow.sendDone(bytes)

    override fun <T> appendNow(
        codec: Codec<T>,
        value: T,
        context: CoroutineContext,
    ): Any = slow.appendNow(codec, value, context)

    override suspend fun <T> appendWaiting(
        codec: Codec<T>,
        value: T,
        policy: Deadline,
        context: CoroutineContext,
    ): Any = slow.appendWaiting(codec, value, policy, context)

    override fun closeAfterFlush(
        policy: Deadline,
        owed: () -> Unit,
        then: suspend () -> Unit,
    ): Boolean = slow.closeAfterFlush(policy, owed, then)

    override fun owedBytes(): Long = slow.owedBytes()

    override fun close() = slow.close()

    override suspend fun flushed(policy: Deadline): Any = slow.flushed(policy)
}

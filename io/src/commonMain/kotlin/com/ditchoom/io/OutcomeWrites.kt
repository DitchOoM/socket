@file:OptIn(ExperimentalSansIoApi::class)
@file:MustUseReturnValues

package com.ditchoom.io

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.codec.Codec
import com.ditchoom.io.chunk.CallBound
import com.ditchoom.io.chunk.MessageTurn
import com.ditchoom.io.chunk.NotNow
import com.ditchoom.io.chunk.WriteRoute
import com.ditchoom.outcome.CloseWriteFailed
import com.ditchoom.outcome.DeadlinePassed
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import com.ditchoom.outcome.TransferFailed
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.ExperimentalSansIoApi
import kotlin.coroutines.CoroutineContext
import kotlin.time.Duration

/**
 * The [WriteRoute] of a byte sink that takes one whole buffer at a time and answers an [Outcome], never an exception: a
 * file, an in-memory sink. [write] takes every remaining byte of the buffer or answers why not. One caller's sends land in
 * the order it made them, and two callers wait for each other, never interleave, as on a socket.
 *
 * A sink that can take bytes without waiting says so ([OneByOne.takeNow]); any other (a file takes its bytes on a call that suspends) has
 * [ChunkedSends] wait for [write]. It is also the sink's [ThrownFailures]: the failure [write] answered is the one the send
 * ends with; anything else thrown is a bug and is thrown on.
 */
internal class OutcomeWrites(
    override val clock: Clock,
    private val sink: OneByOne,
) : WriteRoute,
    ThrownFailures {
    private val turn = MessageTurn()

    override fun now(bytes: ReadBuffer): Any = atOnce(bytes)

    override fun atOnce(bytes: ReadBuffer): Any {
        if (!turn.tryTake()) return NotNow
        try {
            return if (sink.takeNow(bytes)) Unit else NotNow
        } finally {
            turn.give()
        }
    }

    override suspend fun write(
        bytes: ReadBuffer,
        deadline: Duration,
    ) = inTurn(deadline) { sink.take(bytes, it) }

    override suspend fun writeGroup(
        buffers: List<ReadBuffer>,
        deadline: Duration,
    ) = inTurn(deadline) { sink.takeAll(buffers, it) }

    private suspend inline fun inTurn(
        deadline: Duration,
        send: (Duration) -> Outcome<Unit, Failure>,
    ) {
        val left = turn.take(deadline, clock)
        if (left == MessageTurn.PASSED) throw Refused(DeadlinePassed(0))
        try {
            send(left).fold({}, { failure: Failure -> throw Refused(failure) })
        } finally {
            turn.give()
        }
    }

    /** [finish] in its place in the order: after every write before it, and with no write running beside it. */
    suspend fun <F : Failure> finishing(finish: suspend () -> Outcome<Unit, F>): Outcome<Unit, F> = turn.holding { finish() }

    override fun failure(thrown: Throwable): Failure = if (thrown is Refused) thrown.failure else throw thrown

    /** The sink answered [failure] for a write: carried from [write] to [failure] of the same send. */
    private class Refused(
        val failure: Failure,
    ) : Exception()
}

/** What a message of several buffers ends with whose next one failed with this: a bound that passed counts the [before] bytes of those ahead of it. */
@Suppress("UNCHECKED_CAST") // a DeadlinePassed becomes a DeadlinePassed: the answer is of the type this was
internal fun <F : Failure> F.afterSending(before: Long): F =
    if (this is DeadlinePassed &&
        before > 0
    ) {
        DeadlinePassed(before + bytesTaken) as F
    } else {
        this
    }

/** What [OutcomeWrites] writes to, in its turn. */
internal interface OneByOne {
    /** Takes every remaining byte of [bytes] without waiting and moves past them, or takes none and answers false: [take] says why, or waits. */
    fun takeNow(bytes: ReadBuffer): Boolean = false

    suspend fun take(
        bytes: ReadBuffer,
        deadline: Duration,
    ): Outcome<Unit, Failure>

    /** Takes several buffers as one message. When it stops with some of them taken, it ends the sink's direction with no clean end. */
    suspend fun takeAll(
        buffers: List<ReadBuffer>,
        deadline: Duration,
    ): Outcome<Unit, Failure>
}

/** The scoped sends of a sink that takes a buffer at a time, with the place of its finish among them. */
@InternalIoApi
class OneByOneSends internal constructor(
    writes: OutcomeWrites,
    memoryOf: () -> BufferFactory,
) : ChunkedSends(writes, writes, memoryOf) {
    // The route it was made with: a field of its own would be one more in every stream.
    private val writes: OutcomeWrites get() = route as OutcomeWrites

    /**
     * Runs [finish], which ends the sink's direction, after everything written before it, what is queued too; no other write runs
     * beside it. Every `closeWrite` over these sends goes through it, so that a clean end follows whole messages only.
     */
    suspend fun finishing(finish: suspend () -> Outcome<Unit, CloseWriteFailed>): Outcome<Unit, CloseWriteFailed> {
        val owed = flushed(Deadline.UntilClosed)
        return if (owed is Failure) Outcome.failed(transferFailed(owed)) else writes.finishing(finish)
    }

    /** [finishing], for a finish that can fail only as a write does: the answer says so too. */
    suspend fun finishingTransfer(finish: suspend () -> Outcome<Unit, TransferFailed>): Outcome<Unit, TransferFailed> {
        val owed = flushed(Deadline.UntilClosed)
        return if (owed is Failure) Outcome.failed(transferFailed(owed)) else writes.finishing(finish)
    }
}

/** The scoped sends of a byte sink that answers an [Outcome] for each whole buffer, and nobody finishes: a file, an in-memory sink. */
@Suppress("ktlint:standard:function-naming")
@InternalIoApi
fun ScopedSends(take: suspend (ReadBuffer, Duration) -> Outcome<Unit, Failure>): OneByOneSends =
    ScopedSends({ BufferFactory.Default }, clock = MonotonicClock, cut = { }, take = take)

/**
 * The scoped sends of a stream that takes a buffer at a time ([take]), whose staging and queue take memory from [memoryOf], read at the
 * first one: the link's own factory (`TransportConfig.bufferFactory`), never a private allocator. A write of several buffers that stopped after
 * some of them runs [cut], which must end the direction with no clean end. [takeNow] is [take] for a stream that can take the bytes without
 * waiting: all of them, moved past, or none and false.
 */
@Suppress("ktlint:standard:function-naming")
@InternalIoApi
fun ScopedSends(
    memoryOf: () -> BufferFactory,
    clock: Clock,
    cut: () -> Unit,
    takeNow: (ReadBuffer) -> Boolean = { false },
    take: suspend (ReadBuffer, Duration) -> Outcome<Unit, Failure>,
): OneByOneSends = OneByOneSends(OutcomeWrites(clock, wholeBuffers(clock, cut, takeNow, take)), memoryOf)

/**
 * The scoped sends of a sink that nobody closes and that may be gone when its caller goes on: a file. Nothing is queued: what `queue` was given
 * is with the sink when it answers, as with a write, and a flush has nothing to wait for.
 */
@InternalIoApi
class UnqueuedSends private constructor(
    writes: OutcomeWrites,
    memoryOf: () -> BufferFactory,
) : ChunkedSends(writes, writes, memoryOf) {
    constructor(
        memoryOf: () -> BufferFactory,
        clock: Clock,
        take: suspend (ReadBuffer, Duration) -> Outcome<Unit, Failure>,
    ) : this(OutcomeWrites(clock, wholeBuffers(clock, { }, { false }, take)), memoryOf)

    override fun <T> appendNow(
        codec: Codec<T>,
        value: T,
        context: CoroutineContext,
    ): Any = NotNow

    override suspend fun <T> appendWaiting(
        codec: Codec<T>,
        value: T,
        policy: Deadline,
        context: CoroutineContext,
    ): Any = sendUnqueued(codec, value, policy)
}

/** [OneByOne] over a [take] of one whole buffer: a message of several that stopped after some of them runs [cut]. */
private fun wholeBuffers(
    clock: Clock,
    cut: () -> Unit,
    takeNow: (ReadBuffer) -> Boolean,
    take: suspend (ReadBuffer, Duration) -> Outcome<Unit, Failure>,
): OneByOne =
    object : OneByOne {
        override fun takeNow(bytes: ReadBuffer): Boolean = takeNow.invoke(bytes)

        override suspend fun take(
            bytes: ReadBuffer,
            deadline: Duration,
        ) = take.invoke(bytes, deadline)

        override suspend fun takeAll(
            buffers: List<ReadBuffer>,
            deadline: Duration,
        ): Outcome<Unit, Failure> {
            val bound = CallBound.of(deadline, clock)
            var taken = 0
            var went = 0L
            try {
                while (taken < buffers.size) {
                    val left = if (taken == 0) deadline else bound.left(clock)
                    if (!left.isPositive()) return Outcome.failed(DeadlinePassed(went))
                    val size = buffers[taken].remaining()
                    take.invoke(buffers[taken], left).fold({ taken += 1 }, { return Outcome.failed(it.afterSending(went)) })
                    went += size
                }
                return Outcome.Ok
            } finally {
                if (taken in 1 until buffers.size) cut()
            }
        }
    }

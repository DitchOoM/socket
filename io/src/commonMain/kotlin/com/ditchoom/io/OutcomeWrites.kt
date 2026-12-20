package com.ditchoom.io

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.io.chunk.WriteRoute
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.time.Duration

/**
 * The [WriteRoute] of a byte sink that takes one whole buffer at a time and answers an [Outcome], never an exception: a
 * file, an in-memory sink. [write] takes every remaining byte of the buffer or answers why not. One caller's sends land in
 * the order it made them, and two callers wait for each other, never interleave, as on a socket.
 *
 * A send never completes at once (a file takes its bytes on a call that suspends), so [now] answers not-now and
 * [ChunkedSends] waits for [write]. It is also the sink's [ThrownFailures]: the failure [write] answered is the one the send
 * ends with; anything else thrown is a bug and is thrown on.
 */
internal class OutcomeWrites(
    private val take: suspend (ReadBuffer, Duration) -> Outcome<Unit>,
) : WriteRoute,
    ThrownFailures {
    private val order = Mutex()

    override suspend fun write(
        bytes: ReadBuffer,
        deadline: Duration,
    ) = order.withLock {
        take(bytes, deadline).fold({}, { failure: Failure -> throw Refused(failure) })
    }

    override fun failure(thrown: Throwable): Failure = if (thrown is Refused) thrown.failure else throw thrown

    /** The sink answered [failure] for a write: carried from [write] to [failure] of the same send. */
    private class Refused(
        val failure: Failure,
    ) : Exception()
}

/** The scoped sends of a byte sink that answers an [Outcome] for each whole buffer. */
@Suppress("ktlint:standard:function-naming")
@InternalIoApi
fun ScopedSends(take: suspend (ReadBuffer, Duration) -> Outcome<Unit>): ChunkedSends = OutcomeWrites(take).let { ChunkedSends(it, it) }

/**
 * [ScopedSends] whose staging and codec writes take memory from [memoryOf], read at the first one: the link's own factory
 * (`TransportConfig.bufferFactory`), never a private allocator.
 */
@Suppress("ktlint:standard:function-naming")
@InternalIoApi
fun ScopedSends(
    memoryOf: () -> BufferFactory,
    take: suspend (ReadBuffer, Duration) -> Outcome<Unit>,
): ChunkedSends = OutcomeWrites(take).let { ChunkedSends(it, it, memoryOf) }

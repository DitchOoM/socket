package com.ditchoom.transport.io

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.io.LocalStall
import com.ditchoom.io.WriteResult
import com.ditchoom.io.chunk.NotNow
import com.ditchoom.io.chunk.NowWrite
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.SocketTimeoutException
import com.ditchoom.transport.TimeoutContext
import com.ditchoom.transport.asWriteException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.time.Duration

/** How a link's scoped sends reach it: every call's bytes whole, from any number of callers. */
@InternalSocketApi
interface WriteRoute {
    /**
     * Writes all of [bytes] without waiting and answers [Unit], answers the [Throwable] the link's write failed with, or
     * answers a [NowWrite] that took [bytes] and finishes by itself, or [NotNow] with none of them taken.
     */
    fun now(bytes: ReadBuffer): Any = NotNow

    /** Writes all of [bytes] within [deadline]; throws as the link's writes do. */
    suspend fun write(
        bytes: ReadBuffer,
        deadline: Duration,
    )
}

/** A link whose own [write] takes a buffer whole and orders its callers. */
@InternalSocketApi
class OrderedWrites(
    private val write: suspend (ReadBuffer, Duration) -> WriteResult,
) : WriteRoute {
    override suspend fun write(
        bytes: ReadBuffer,
        deadline: Duration,
    ) {
        if (!bytes.hasRemaining()) return
        write.invoke(bytes, deadline).settle(deadline)
        if (bytes.hasRemaining()) throw notTaken(deadline)
    }
}

/** A link whose [write] may take part of a buffer, or must not be called twice at once: one caller at a time, to its end. */
@InternalSocketApi
class OneWriteAtATime(
    private val write: suspend (ReadBuffer, Duration) -> WriteResult,
) : WriteRoute {
    private val order = Mutex()

    override suspend fun write(
        bytes: ReadBuffer,
        deadline: Duration,
    ) = order.withLock {
        while (bytes.hasRemaining()) write.invoke(bytes, deadline).settle(deadline)
    }
}

/** Nothing happens for a write that took bytes; a write that took none throws what it ended with or timed out as. */
@InternalSocketApi
fun WriteResult.settle(deadline: Duration) {
    when (this) {
        is WriteResult.Wrote, WriteResult.NothingToWrite -> Unit
        is WriteResult.TimedOut -> throw notTaken(deadline)
        is WriteResult.Ended -> throw end.asWriteException(deadline)
    }
}

/** A link that took none of the bytes of a write within [deadline], and has not failed. */
@InternalSocketApi
fun notTaken(deadline: Duration) = SocketTimeoutException(TimeoutContext.Write(deadline), LocalStall.Unsupported)

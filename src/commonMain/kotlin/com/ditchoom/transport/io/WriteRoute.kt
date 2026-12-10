package com.ditchoom.transport.io

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.flow.ByteSinkStalledException
import com.ditchoom.buffer.flow.BytesWritten
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.SocketWriteStalledException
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
    private val write: suspend (ReadBuffer, Duration) -> BytesWritten,
) : WriteRoute {
    override suspend fun write(
        bytes: ReadBuffer,
        deadline: Duration,
    ) {
        write.invoke(bytes, deadline)
        if (bytes.hasRemaining()) throw stalled(bytes)
    }
}

/** A link whose [write] may take part of a buffer, or must not be called twice at once: one caller at a time, to its end. */
@InternalSocketApi
class OneWriteAtATime(
    private val write: suspend (ReadBuffer, Duration) -> BytesWritten,
) : WriteRoute {
    private val order = Mutex()

    override suspend fun write(
        bytes: ReadBuffer,
        deadline: Duration,
    ) = order.withLock {
        while (bytes.hasRemaining()) if (write.invoke(bytes, deadline).count == 0) throw stalled(bytes)
    }
}

/** A link that took none of [bytes], and has not failed. */
@InternalSocketApi
fun stalled(bytes: ReadBuffer) = SocketWriteStalledException(ByteSinkStalledException(accepted = 0, pending = bytes.remaining()))

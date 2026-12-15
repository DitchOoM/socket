package com.ditchoom.transport.io

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.io.BytesWritten
import com.ditchoom.io.LocalStall
import com.ditchoom.io.WriteResult
import com.ditchoom.io.chunk.NotNow
import com.ditchoom.io.chunk.PackingWriter
import com.ditchoom.io.chunk.WriteRoute
import com.ditchoom.outcome.Outcome
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.SocketTimeoutException
import com.ditchoom.transport.TimeoutContext
import com.ditchoom.transport.asWriteException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.time.Duration

/** A link whose own [write] takes a buffer whole and orders its callers. */
@InternalSocketApi
class OrderedWrites(
    private val write: suspend (ReadBuffer, Duration) -> WriteResult,
    /** The link's own gather (`writeGathered`): several buffers in one operating-system call; null writes them one after another. */
    private val gather: (suspend (List<ReadBuffer>, Duration) -> Outcome<BytesWritten>)? = null,
    /** The link's packing writer when it is open and can take bytes at once; null otherwise. Used for the runs of codec writes only: a plain send is unchanged. */
    private val packer: (() -> PackingWriter?)? = null,
) : WriteRoute {
    override fun nowRuns(buffers: List<ReadBuffer>): Any {
        val writer = packer?.invoke() ?: return NotNow
        return if (buffers.size == 1) writer.writeNow(buffers[0]) else writer.writeGroupNow(buffers)
    }

    override suspend fun writeGroup(
        buffers: List<ReadBuffer>,
        deadline: Duration,
    ) {
        val together = gather
        if (together == null || buffers.size < 2) return super.writeGroup(buffers, deadline)
        together.invoke(buffers, deadline).fold({}, { failure -> throw failure.asWriteException(deadline) })
    }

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

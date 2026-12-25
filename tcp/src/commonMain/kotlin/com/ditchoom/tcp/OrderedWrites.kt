package com.ditchoom.tcp

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.io.BytesWritten
import com.ditchoom.io.LocalStall
import com.ditchoom.io.WriteResult
import com.ditchoom.io.chunk.NotNow
import com.ditchoom.io.chunk.PackingWriter
import com.ditchoom.io.chunk.WriteRoute
import com.ditchoom.outcome.Outcome
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.TransportException
import com.ditchoom.transport.TransportFailure
import com.ditchoom.transport.asWriteException
import kotlin.time.Duration

/** A link whose own [write] takes a buffer whole and orders its callers. */
@InternalSocketApi
class OrderedWrites(
    private val write: suspend (ReadBuffer, Duration) -> WriteResult,
    /** The link's own gather (`writeGathered`): several buffers as one message. */
    private val gather: suspend (List<ReadBuffer>, Duration) -> Outcome<BytesWritten>,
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
        writeGroupInOrder(deadline) { gather.invoke(buffers, deadline) }
    }

    override suspend fun write(
        bytes: ReadBuffer,
        deadline: Duration,
    ) {
        writeInOrder(bytes, deadline) { write.invoke(bytes, deadline) }
    }
}

/** What [OrderedWrites.write] does, for a link that is its own route and keeps no object for it: [bytes] whole, by [write]. */
internal inline fun writeInOrder(
    bytes: ReadBuffer,
    deadline: Duration,
    write: () -> WriteResult,
) {
    if (!bytes.hasRemaining()) return
    write().settle(deadline)
    if (bytes.hasRemaining()) throw notTaken(deadline)
}

/** What [OrderedWrites.writeGroup] does, for a link that is its own route: one message, by [gather]. */
internal inline fun writeGroupInOrder(
    deadline: Duration,
    gather: () -> Outcome<BytesWritten>,
) = gather().fold({}, { failure -> throw failure.asWriteException(deadline) })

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
fun notTaken(deadline: Duration) = TransportException(TransportFailure.Timeout.Write(deadline, LocalStall.Unsupported))

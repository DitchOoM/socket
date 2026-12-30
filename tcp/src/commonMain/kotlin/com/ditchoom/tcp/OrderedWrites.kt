@file:OptIn(ExperimentalSansIoApi::class)

package com.ditchoom.tcp

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.io.LocalStall
import com.ditchoom.io.Portion
import com.ditchoom.io.chunk.NotNow
import com.ditchoom.io.chunk.PackingWriter
import com.ditchoom.io.chunk.WriteRoute
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.TransportException
import com.ditchoom.transport.TransportFailure
import kotlin.time.Duration

/** A link whose own [write] takes a buffer whole and orders its callers. What either function throws is the write's failure. */
@InternalSocketApi
class OrderedWrites(
    /** The clock of the link's config. */
    override val clock: Clock,
    private val write: suspend (ReadBuffer, Duration) -> Unit,
    /** The link's own gather: several buffers as one message. */
    private val gather: suspend (List<ReadBuffer>, Duration) -> Unit,
    /** The link's packing writer when it is open and can take bytes at once; null otherwise. Used for the runs of codec writes only: a plain send is unchanged. */
    private val packer: (() -> PackingWriter?)? = null,
    private val sealing: PortionSealing = PortionSealing.Never,
) : WriteRoute {
    /** A link that seals records reads its bytes in steps of its own; nothing for one that packs. */
    override suspend fun writePortion(portion: Portion) {
        val seals = sealing
        if (seals is PortionSealing.By && seals.write(portion)) return
        // None for a link that is not open, which its own write says.
        packer?.invoke()?.let { return it.writePortion(portion) } ?: super.writePortion(portion)
    }

    override fun nowRuns(buffers: List<ReadBuffer>): Any {
        val writer = packer?.invoke() ?: return NotNow
        return if (buffers.size == 1) writer.writeNow(buffers[0]) else writer.writeGroupNow(buffers)
    }

    override suspend fun writeGroup(
        buffers: List<ReadBuffer>,
        deadline: Duration,
    ) = gather.invoke(buffers, deadline)

    override suspend fun write(
        bytes: ReadBuffer,
        deadline: Duration,
    ) {
        writeInOrder(bytes, deadline) { write.invoke(bytes, deadline) }
    }
}

/** How a link that seals its bytes writes a [Portion]: a step of the portion's for each read of its memory. */
@InternalSocketApi
sealed interface PortionSealing {
    data object Never : PortionSealing

    /** [write] writes all of a portion, or takes none of it and answers false: it is not sealing now. */
    class By(
        val write: suspend (Portion) -> Boolean,
    ) : PortionSealing
}

/** What [OrderedWrites.write] does, for a link that is its own route and keeps no object for it: [bytes] whole, by [write]. */
internal inline fun writeInOrder(
    bytes: ReadBuffer,
    deadline: Duration,
    write: () -> Unit,
) {
    if (!bytes.hasRemaining()) return
    write()
    if (bytes.hasRemaining()) throw notTaken(deadline)
}

/** A link that took none of the bytes of a write within [deadline], and has not failed. */
@InternalSocketApi
fun notTaken(deadline: Duration) = TransportException(TransportFailure.Timeout.Write(deadline, LocalStall.Unsupported, bytesTaken = 0))

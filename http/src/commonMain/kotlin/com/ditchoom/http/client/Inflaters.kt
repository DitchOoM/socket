package com.ditchoom.http.client

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.MiB
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.compression.CompressionAlgorithm
import com.ditchoom.buffer.compression.StreamingDecompressor
import com.ditchoom.buffer.compression.create
import kotlin.concurrent.atomics.AtomicReference

/** A place for a spare [Inflater]. */
internal sealed interface InflaterSlot {
    object Empty : InflaterSlot

    /** The client is over: nothing is kept any more. */
    object Closed : InflaterSlot
}

/**
 * The gzip state of one content at a time, its output in chunks from the client's memory. A step takes a slice of what came, because the
 * decompressor unpacks all it is given and one byte can become [MOST_FROM_ONE].
 */
internal class Inflater(
    buffers: BufferFactory,
) : InflaterSlot {
    private val gzip = StreamingDecompressor.create(CompressionAlgorithm.Gzip, buffers, CHUNK)

    /**
     * Unpacks at most [most] bytes of [packed], which is read as far, and hands on all they say: what the server flushed does not wait for
     * more. A chunk is whoever's [to] is.
     *
     * @throws com.ditchoom.buffer.compression.CompressionException when they are not gzip.
     */
    fun step(
        packed: ReadBuffer,
        most: Int,
        to: (ReadBuffer) -> Unit,
    ) {
        val end = packed.limit()
        packed.setLimit(minOf(end, packed.position() + most))
        try {
            gzip.decompress(packed, to)
            gzip.flush(to)
        } finally {
            packed.setLimit(end)
        }
    }

    /** @throws com.ditchoom.buffer.compression.CompressionException when the content does not end here. */
    fun finish(to: (ReadBuffer) -> Unit) = gzip.finish(to)

    fun rest() = gzip.reset()

    fun close() = gzip.close()

    companion object {
        /** Deflate's longest match, 258 bytes, takes two bits at least. */
        const val MOST_FROM_ONE = 1032

        /** What one buffer of unpacked bytes holds: a small answer in one, and the smallest class of the I/O pool. */
        const val CHUNK_BYTES = 4096
        private val CHUNK = CHUNK_BYTES.bytes
    }
}

/** The spare [Inflater]s of a client: about 40 KiB of zlib's memory each, so only a few, and none before the first packed answer. */
internal class Inflaters(
    private val buffers: BufferFactory,
    heldBytes: ByteCount = 1.MiB,
) {
    /** What they may unpack ahead of the blocks that read. */
    val room = UnpackedRoom(heldBytes)
    private val slots = Array(SPARE) { AtomicReference<InflaterSlot>(InflaterSlot.Empty) }

    fun take(): Inflater {
        for (slot in slots) {
            val spare = slot.load()
            if (spare is Inflater && slot.compareAndSet(spare, InflaterSlot.Empty)) return spare
        }
        return Inflater(buffers)
    }

    /** [inflater]'s content is over, or was left in the middle. */
    fun giveBack(inflater: Inflater) {
        inflater.rest()
        for (slot in slots) if (slot.compareAndSet(InflaterSlot.Empty, inflater)) return
        inflater.close()
    }

    /** The client is over: what is spare goes back now, what a call has when it is given back. */
    fun close() {
        for (slot in slots) {
            val spare = slot.exchange(InflaterSlot.Closed)
            if (spare is Inflater) spare.close()
        }
    }

    private companion object {
        const val SPARE = 8
    }
}

/**
 * THE RULE for unpacking, whoever reads: between two points of cancellation (a turn for others, where a cancel and a deadline count) a bounded
 * amount of packed bytes AND of unpacked ones. Packed bytes that become little are paid for by [PAUSE]; a few that become a great deal by
 * [OUTPUT]. A read of a block gives its turn in `ContentSource`, a content read whole in `WholeContent`.
 */
internal object UnpackTurn {
    /**
     * Packed bytes more than came of them, after which a read gives a turn. Work: tenths of a millisecond up to 2.2 ms on a fast computer for
     * 64 KiB of the dearest packed nothing (empty dynamic blocks, each with its tables), a few times that on a phone. An ordinary content
     * never comes to it: it is larger unpacked.
     */
    const val PAUSE = 64 * 1024

    /** Unpacked bytes after which a read gives a turn, whatever they cost on the wire: a few milliseconds of making and counting. */
    const val OUTPUT = 4 * 1024 * 1024
}

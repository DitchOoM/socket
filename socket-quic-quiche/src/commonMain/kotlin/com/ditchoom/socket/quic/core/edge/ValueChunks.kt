package com.ditchoom.socket.quic.core.edge

import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.codec.EncodeContext
import com.ditchoom.buffer.codec.Encoder
import com.ditchoom.buffer.codec.WireSize
import com.ditchoom.socket.quic.core.observe.Queue
import com.ditchoom.socket.quic.core.stream.WriteEnd

/** Whether bytes may still join a chunk: the queue's own chunk, a buffer handed over whole, or one value's own chunk. */
internal enum class ChunkKind { Copies, HandedOver, Own }

/**
 * [SendChunks] that the sender also encodes values into, in place ([encodeIn]): a value is written past the tail and
 * counted only when its encoder returned. The loop reads up to the tail, so it never reads a byte of a value still being
 * encoded or rolled back.
 */
@Queue
internal abstract class ValueChunks : SendChunks() {
    /** The bytes past which a value gets a chunk of its own. */
    protected open val ownChunkPast: Int get() = OUTBOX_CAPACITY

    /** Sender only: the writer every value is encoded through, made for the first value, so a stream that sends none pays nothing. */
    private var writer: ValueWriter = ValueWriter.Unmade

    /** Sender: pool memory of at least [size] bytes, with an address, ready to be written from zero, for a value's chunk. */
    protected abstract fun fresh(size: Int): PlatformBuffer

    /** Sender: our FIN is asked for after the byte counted [at], before the bytes that end there are published. */
    protected abstract fun asksFinAt(at: Long)

    /**
     * Inside the gate: encodes [value] in place, all or none. It joins the open chunk when [stated] lets it fit the room
     * there; a value that does not fit leaves the open chunk as it was and is encoded again into a fresh chunk of the
     * size it needs, its own when past [ownChunkPast]. [Queued.Part] when it needs a chunk and no slot is free;
     * [Placed.TooLarge] past [VALUE_MAX_BYTES]. What [encoder] throws leaves the queue as it was and is rethrown unchanged.
     */
    fun <T> encodeIn(
        value: T,
        encoder: Encoder<T>,
        end: WriteEnd,
        stated: WireSize,
    ): Placed {
        val context = EncodeContext.Empty
        var size =
            when (stated) {
                is WireSize.Exact -> stated.bytes
                is WireSize.BackPatch -> encoder.sizeHint(value, context).coerceIn(1, VALUE_MAX_BYTES)
            }
        val open = openRoom()
        if (open > 0 && (stated is WireSize.BackPatch || size <= open)) {
            val chunk = openChunk()
            val start = chunk.position()
            val writer = writerAt(chunk, start, open)
            freedIfThrown({ chunk.position(start) }) { encoder.encode(writer, value, context) }
            val needed = writer.needed()
            if (needed <= open) {
                chunk.position(start + needed)
                if (end == WriteEnd.Finish) asksFinAt(tailCount() + needed)
                extend(needed)
                return Queued.All
            }
            chunk.position(start)
            if (needed > VALUE_MAX_BYTES) return Placed.TooLarge(needed)
            size = needed
        }
        if (slotsFree() == 0) return Queued.Part
        while (true) {
            val chunk = fresh(maxOf(size, 1))
            val room = minOf(chunk.limit(), VALUE_MAX_BYTES)
            val writer = writerAt(chunk, 0, room)
            freedIfThrown({ free(chunk) }) { encoder.encode(writer, value, context) }
            val needed = writer.needed()
            if (needed <= room) return publishValue(chunk, needed, end)
            free(chunk)
            if (needed > VALUE_MAX_BYTES) return Placed.TooLarge(needed)
            size = needed
        }
    }

    /** The sender's writer, aimed at [room] bytes of [into] from [start]. */
    private fun writerAt(
        into: PlatformBuffer,
        start: Int,
        room: Int,
    ): PastEndWriter =
        when (val made = writer) {
            is PastEndWriter -> made.also { it.aim(into, start, room) }
            is ValueWriter.Unmade -> PastEndWriter(into, room).also { it.aim(into, start, room) }.also { writer = it }
        }

    /** Queues a value of [length] bytes encoded from the start of [chunk]: its own chunk when past [ownChunkPast]. */
    private fun publishValue(
        chunk: PlatformBuffer,
        length: Int,
        end: WriteEnd,
    ): Placed {
        if (end == WriteEnd.Finish) asksFinAt(tailCount() + length)
        if (length == 0) {
            free(chunk)
            return Queued.All
        }
        if (length > ownChunkPast) {
            chunk.setLimit(length)
            chunk.position(0)
            publish(chunk, length, ChunkKind.Own)
        } else {
            chunk.position(length)
            publish(chunk, length, ChunkKind.Copies)
        }
        return Queued.All
    }
}

/** A send queue's writer for values: not made until its first value, then that [PastEndWriter] for every value after. */
internal sealed interface ValueWriter {
    data object Unmade : ValueWriter
}

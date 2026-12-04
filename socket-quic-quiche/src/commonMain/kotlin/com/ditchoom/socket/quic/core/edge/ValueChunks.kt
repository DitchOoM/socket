@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.socket.quic.core.edge

import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.codec.EncodeContext
import com.ditchoom.buffer.codec.Encoder
import com.ditchoom.buffer.codec.WireSize
import com.ditchoom.socket.quic.core.observe.Queue
import com.ditchoom.socket.quic.core.stream.WriteEnd
import com.ditchoom.socket.quic.core.udp.ChainLinks
import com.ditchoom.socket.quic.core.udp.ChainStart
import com.ditchoom.socket.quic.core.udp.ChainWriter
import com.ditchoom.socket.quic.core.udp.PastEndWriter
import com.ditchoom.socket.quic.core.udp.ValueWriter
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/**
 * How a stream value that outgrows the open chunk is placed: [Rollback] encodes it again into a fresh chunk of the size
 * it needs; [Continue] goes on into fresh pool chunks and publishes the value's chunks together when its encoder returns.
 * Two schemes only while they are measured against each other; the one that loses is deleted with this switch.
 */
internal enum class ValuePlacing { Rollback, Continue }

/** The scheme each new stream's queue uses, read once when the queue is made. Set by the measurement only. */
internal val valuePlacing = AtomicReference(ValuePlacing.Rollback)

/** Whether bytes may still join a chunk: the queue's own chunk, a buffer handed over whole, or one value's own chunk. */
internal enum class ChunkKind { Copies, HandedOver, Own }

/**
 * [SendChunks] that the sender also encodes values into, in place ([encodeIn]): a value is written past the tail and
 * counted only when its encoder returned. The loop reads up to the tail, so it never reads a byte of a value still being
 * encoded or rolled back.
 */
@Queue
internal abstract class ValueChunks(
    private val placing: ValuePlacing = valuePlacing.load(),
) : SendChunks() {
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
    ): Placed =
        when (placing) {
            ValuePlacing.Rollback -> rolledBackIn(value, encoder, end, stated)
            ValuePlacing.Continue -> continuedIn(value, encoder, end, stated)
        }

    private fun <T> rolledBackIn(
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
            is ValueWriter.Unmade, is ChainWriter -> PastEndWriter(into, room).also { it.aim(into, start, room) }.also { writer = it }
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

    /**
     * [ValuePlacing.Continue]: the value is encoded into the rest of the open chunk, then into fresh pool chunks as it
     * fills, each written once. Its chunks are published together when the encoder returned, so a length patched into an earlier
     * chunk lands before the loop can read it, and what the encoder throws drops them. [Queued.Part] when its chunks
     * need more slots than are free.
     */
    private fun <T> continuedIn(
        value: T,
        encoder: Encoder<T>,
        end: WriteEnd,
        stated: WireSize,
    ): Placed {
        val context = EncodeContext.Empty
        val hint =
            when (stated) {
                is WireSize.Exact -> stated.bytes
                is WireSize.BackPatch -> encoder.sizeHint(value, context).coerceIn(1, VALUE_MAX_BYTES)
            }
        val open = openRoom()
        val outgrows = open == 0 || (stated is WireSize.Exact && stated.bytes > open)
        if (outgrows && slotsFree() == 0) return Queued.Part
        val writer = chain().begun()
        val chain = writer.links
        if (open > 0) {
            val chunk = openChunk()
            chain.beginIn(chunk, chunk.position(), open, hint)
        } else {
            chain.beginFresh(hint)
        }
        freedIfThrown({ chain.abandon() }) { encoder.encode(writer, value, context) }
        val needed = writer.needed()
        if (open > 0 && needed <= open && chain.count() == 1) return joined(chain, needed, end)
        if (needed > VALUE_MAX_BYTES) {
            chain.abandon()
            return Placed.TooLarge(needed)
        }
        if (chain.freshHolding(needed) > slotsFree()) {
            chain.abandon()
            return Queued.Part
        }
        if (end == WriteEnd.Finish) asksFinAt(tailCount() + needed)
        for (link in 0 until chain.count()) {
            val chunk = chain.chunkOf(link)
            val bytes = chain.bytesIn(link, needed)
            when {
                link == 0 && chain.startedIn() == ChainStart.InOpen -> {
                    chunk.position(chain.startOf(0) + bytes)
                    if (bytes > 0) extend(bytes)
                }
                bytes == 0 -> free(chunk)
                else -> {
                    chunk.position(bytes)
                    publish(chunk, bytes, ChunkKind.Copies)
                }
            }
        }
        chain.handedOn()
        return Queued.All
    }

    /** A value of [needed] bytes that stayed within the open chunk: it joins it, as a copy does. */
    private fun joined(
        chain: ChainLinks,
        needed: Int,
        end: WriteEnd,
    ): Placed {
        val chunk = chain.chunkOf(0)
        chunk.position(chain.startOf(0) + needed)
        chain.handedOn()
        if (end == WriteEnd.Finish) asksFinAt(tailCount() + needed)
        extend(needed)
        return Queued.All
    }

    /** The sender's chain writer, made for its first value. */
    private fun chain(): ChainWriter =
        when (val made = writer) {
            is ChainWriter -> made
            is ValueWriter.Unmade, is PastEndWriter -> ChainWriter(VALUE_MAX_BYTES, { fresh(it) }, { free(it) }).also { writer = it }
        }
}

package com.ditchoom.http.client

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.compression.CompressionException
import com.ditchoom.buffer.freeIfNeeded

/** How the content of an answer that is read whole came out. */
internal sealed interface ContentCame {
    object Whole : ContentCame

    /** There is more than the client holds for one: what there is of it is the start. */
    object TooMuch : ContentCame

    /** It is no gzip, or is damaged or cut: what there is of it was good. */
    class Damaged(
        val why: CompressionException,
    ) : ContentCame
}

/**
 * The content of an answer that is read whole, as its decoder reads it: the connection's own bytes, or those unpacked. One for an exchange,
 * [open]ed for an answer and [close]d with it. At most [most] bytes are unpacked, whatever the packed ones would become.
 */
internal class WholeContent(
    private val buffers: BufferFactory,
    private val inflaters: Inflaters,
    private val most: Long,
) {
    var how: ContentCame = ContentCame.Whole
        private set

    /** The content, from its position to its limit. */
    var view: ReadBuffer = ReadBuffer.EMPTY_BUFFER
        private set

    private sealed interface Unpacked {
        object Nothing : Unpacked

        /** All of it so far in the one buffer the inflater filled. */
        class InOne(
            val chunk: ReadBuffer,
        ) : Unpacked

        class Joined(
            val into: PlatformBuffer,
        ) : Unpacked
    }

    private var unpacked: Unpacked = Unpacked.Nothing

    /** How many bytes the content is, as far as it came. */
    var size = 0L
        private set
    private var expected = 0
    private val take: (ReadBuffer) -> Unit = { chunk -> add(chunk) }

    /** Between calls: nothing is known of any content. */
    fun rest() {
        how = ContentCame.Whole
        size = 0
        letGo()
    }

    /** The unpacking in progress: the inflater, and what is left to unpack. */
    private var inflating: InflaterSlot = InflaterSlot.Empty
    private var packed: ReadBuffer = ReadBuffer.EMPTY_BUFFER

    /** Unpacked bytes made, and packed bytes unpacked beyond what came of them, since the last turn. */
    private var made = 0L
    private var unpaid = 0L

    /** Whether [view] and [how] are final. False while [more] has unpacking left. */
    var isOpen = true
        private set

    /**
     * The content of [r], or, [asItCame], for a caller that drops it: it is not unpacked, so nothing is said of what it was, and the bound counts the packed bytes.
     * A packed content is unpacked as far as a turn for others is due (see [UnpackTurn]); [isOpen] is false while [more] has some left.
     */
    fun open(
        r: Reception,
        asItCame: Boolean,
    ) {
        val came = r.contentView()
        how = ContentCame.Whole
        atBound = if (r.tooLarge != 0) ContentCame.TooMuch else ContentCame.Whole
        isOpen = true
        if (r.packing === Packing.None || asItCame) {
            view = came
            size = r.received
            // Nothing is unpacked for a caller that drops the content, so the limit counts the packed bytes that came.
            if (r.received > most) how = ContentCame.TooMuch
        } else {
            begin(came)
        }
        if (isOpen) cutAtBound()
    }

    /** What the connection's cut at the bound makes of the content, once it is unpacked: that is why it is not whole. */
    private var atBound: ContentCame = ContentCame.Whole

    private fun cutAtBound() {
        if (atBound === ContentCame.TooMuch) how = ContentCame.TooMuch
    }

    fun close() {
        view = ReadBuffer.EMPTY_BUFFER
        packed = ReadBuffer.EMPTY_BUFFER
        isOpen = true
        letGo()
        when (val had = unpacked) {
            Unpacked.Nothing -> return
            is Unpacked.InOne -> had.chunk.freeIfNeeded()
            is Unpacked.Joined -> had.into.freeIfNeeded()
        }
        unpacked = Unpacked.Nothing
    }

    /** The unpacking left in the middle goes back. */
    private fun letGo() {
        val used = inflating
        inflating = InflaterSlot.Empty
        if (used is Inflater) inflaters.giveBack(used)
    }

    private fun begin(content: ReadBuffer) {
        size = 0
        made = 0
        unpaid = 0
        // No byte is no gzip, but a whole message that says nothing: an empty content.
        if (content.hasRemaining()) {
            expected = expectedOf(content)
            packed = content
            inflating = inflaters.take()
            isOpen = false
            more()
        } else {
            view = ReadBuffer.EMPTY_BUFFER
        }
    }

    /**
     * Unpacks on, up to the next turn due: false when others are to have it first, and the next call goes on. True when [view] and [how] are final.
     * Between two turns a bounded amount of packed bytes AND of unpacked ones.
     */
    fun more(): Boolean {
        val inflater = inflating
        if (inflater !is Inflater) return true
        try {
            while (packed.hasRemaining() && how !== ContentCame.TooMuch) {
                val from = packed.position()
                val before = size
                inflater.step(packed, SLICE, take)
                made += size - before
                unpaid = maxOf(0L, unpaid + (packed.position() - from) - (size - before))
                if (made >= UnpackTurn.OUTPUT || unpaid >= UnpackTurn.PAUSE) {
                    made = 0
                    unpaid = 0
                    return false
                }
            }
            if (how === ContentCame.Whole) inflater.finish(take)
        } catch (damaged: CompressionException) {
            if (how === ContentCame.Whole) how = ContentCame.Damaged(damaged)
        }
        letGo()
        packed = ReadBuffer.EMPTY_BUFFER
        view =
            when (val got = unpacked) {
                Unpacked.Nothing -> ReadBuffer.EMPTY_BUFFER
                is Unpacked.InOne -> got.chunk
                is Unpacked.Joined -> got.into.also { it.resetForRead() }
            }
        isOpen = true
        cutAtBound()
        return true
    }

    private fun add(chunk: ReadBuffer) {
        val room = most - size
        if (chunk.remaining() > room) {
            // As with a content that is not packed, the start stays: it is the failure's evidence.
            how = ContentCame.TooMuch
            chunk.setLimit(chunk.position() + room.toInt())
        }
        if (!chunk.hasRemaining()) return chunk.freeIfNeeded()
        size += chunk.remaining()
        val had = unpacked
        if (had === Unpacked.Nothing) {
            unpacked = Unpacked.InOne(chunk)
            return
        }
        try {
            joined(had).write(chunk)
        } finally {
            chunk.freeIfNeeded()
        }
    }

    /** One buffer with room for [size] bytes, holding what [had] holds. */
    private fun joined(had: Unpacked): PlatformBuffer {
        if (had is Unpacked.Joined && had.into.capacity >= size) return had.into
        val room = if (expected >= size) expected.toLong() else maxOf(size, minOf(size * 2, most))
        val grown = buffers.allocate(room.bytes)
        when (had) {
            Unpacked.Nothing -> Unit
            is Unpacked.InOne -> {
                grown.write(had.chunk)
                had.chunk.freeIfNeeded()
            }
            is Unpacked.Joined -> {
                had.into.resetForRead()
                grown.write(had.into)
                had.into.freeIfNeeded()
            }
        }
        unpacked = Unpacked.Joined(grown)
        return grown
    }

    /**
     * How large [packed] says it is: gzip ends with the length of its last member, lowest byte first. A hint for one buffer of the right size:
     * never more than [most], nor than so many bytes can become.
     */
    private fun expectedOf(packed: ReadBuffer): Int {
        val end = packed.limit()
        if (packed.remaining() < TRAILER) return 0
        var length = 0L
        for (i in 1..TRAILER) length = (length shl 8) or (packed[end - i].toLong() and 0xFF)
        return minOf(length, most, packed.remaining().toLong() * Inflater.MOST_FROM_ONE).toInt()
    }

    private companion object {
        /** How much is unpacked before the bound is looked at again: at most 8 MiB of output, for a runtime that makes it in one piece (Node). */
        const val SLICE = 8 * 1024
        const val TRAILER = 4
    }
}

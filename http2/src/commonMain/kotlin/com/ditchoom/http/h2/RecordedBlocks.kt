package com.ditchoom.http.h2

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.pool.ByteSegments
import com.ditchoom.http.ExperimentalHttpApi
import com.ditchoom.http.FieldHiding
import com.ditchoom.http.Huffman
import com.ditchoom.http.HuffmanStandIn
import com.ditchoom.http.h2.H2Wire.FRAME_HEADER
import com.ditchoom.sansio.Credit
import com.ditchoom.sansio.Inlet
import com.ditchoom.sansio.Outlet

// What a recorded HTTP/2 connection says of the secret fields in its header blocks (FieldHiding). Nothing of it runs without a recording.

/**
 * What a recording has in the place of the header blocks that arrive. A block's octets are withheld as they come and shown once it is
 * decoded, with each secret value replaced by one of the same encoded and decoded length: a replay's decoder takes the same steps, and its
 * table evicts the same entries.
 */
internal sealed interface BlocksRead {
    object Off : BlocksRead

    @OptIn(ExperimentalHttpApi::class)
    class On(
        val hiding: FieldHiding.On,
        private val factory: BufferFactory,
    ) : BlocksRead {
        private var input: Inlet = Unoffered

        /** Whether the frame being read was a block that is decoded, and so shown. */
        private var told = Owed.No

        // The secret strings of the block, five numbers each: where its octets start and end in the block, where its value does in the
        // arena, and 1 when it is in Huffman code.
        private val found = ArrayList<Int>()

        /** Where the decoder has read to, and what ended it when it stopped there. */
        private var reached = 0
        private var stop: Stop = Stop.Elsewhere

        /** What a block that cannot be decoded stopped at. */
        private sealed interface Stop {
            /** Something that is no secret: it stays as it is. */
            object Elsewhere : Stop

            /** A secret string from [from], which is no valid Huffman code. */
            class Invalid(
                val from: Int,
            ) : Stop

            /** A secret string from [from], for which there was no room; [huffman] when it is in that code. */
            class NoRoom(
                val from: Int,
                val huffman: Owed,
            ) : Stop

            /** A secret string from [from] that is longer than the block. */
            class Cut(
                val from: Int,
            ) : Stop
        }

        fun offered(input: Inlet) {
            this.input = input
        }

        /** The next frame of the offer is read. */
        fun frame() {
            told = Owed.No
        }

        /** The turn is over: of what it left unread, the recording has the next frame's header, which is what this side looked at. */
        fun left(b: ReadBuffer) {
            val from = b.position() + FRAME_HEADER
            if (from < b.limit()) input.withhold(from, b.limit())
        }

        /** The octets of a block's fragment at `[from, to)` of the offer: nobody knows yet what they say. */
        fun fragment(
            from: Int,
            to: Int,
        ) = input.withhold(from, to)

        /** A frame that failed: its payload from [from] is shown only if it was a block that was decoded. */
        fun failed(
            from: Int,
            to: Int,
        ) {
            if (told == Owed.No && from < to) input.withhold(from, to)
        }

        // ── what the decoder says ────────────────────────────────────────────────────────────────────────────────────

        fun begin(from: Int) {
            found.clear()
            reached = from
            stop = Stop.Elsewhere
        }

        fun read(to: Int) {
            reached = to
        }

        /** The octets at `[from, to)` of the block are a secret value, [start] until [end] of the arena. */
        fun secret(
            from: Int,
            to: Int,
            start: Int,
            end: Int,
            huffman: Owed,
        ) {
            found.add(from)
            found.add(to)
            found.add(start)
            found.add(end)
            found.add(if (huffman == Owed.Yes) 1 else 0)
            reached = to
        }

        fun invalid(from: Int) {
            stop = Stop.Invalid(from)
        }

        fun noRoom(
            from: Int,
            huffman: Owed,
        ) {
            stop = Stop.NoRoom(from, huffman)
        }

        fun cut(from: Int) {
            stop = Stop.Cut(from)
        }

        /** The block at `[from, to)` of [block] is decoded, its values in [arena], or could not be ([whole] is no): the recording has it now. */
        fun decoded(
            block: ReadBuffer,
            from: Int,
            to: Int,
            arena: ReadBuffer,
            whole: Owed,
        ) {
            told = Owed.Yes
            if (from == to) return input.reveal(block, from)
            val shown = factory.allocate((to - from).bytes)
            try {
                for (i in from until to) shown[i - from] = block[i]
                for (i in found.indices step 5) stand(shown, from, arena, i)
                if (whole == Owed.No) hideRest(shown, from, to)
                input.reveal(shown, 0)
            } finally {
                shown.freeNativeMemory()
            }
        }

        private fun stand(
            shown: PlatformBuffer,
            from: Int,
            arena: ReadBuffer,
            i: Int,
        ) {
            val first = found[i]
            val octets = found[i + 1] - first
            if (octets == 0) return
            shown.position(first - from)
            if (found[i + 4] == 1) {
                Huffman.encode(HuffmanStandIn.received(arena, found[i + 2], found[i + 3], octets), shown)
            } else {
                for (c in HuffmanStandIn.receivedPlain(arena, found[i + 2], found[i + 3])) shown.writeByte(c.code.toByte())
            }
        }

        /** What the decoder never came to is not in the recording, and the string it stopped at stops a replay's decoder the same way. */
        private fun hideRest(
            shown: PlatformBuffer,
            from: Int,
            to: Int,
        ) {
            val (first, filler) =
                when (val at = stop) {
                    Stop.Elsewhere -> reached to UNREAD
                    is Stop.Invalid -> at.from to ALL_ONES
                    is Stop.NoRoom -> at.from to if (at.huffman == Owed.Yes) SHORTEST_CODES else UNREAD
                    is Stop.Cut -> at.from to UNREAD
                }
            for (i in first until to) shown[i - from] = filler
        }

        private companion object {
            const val UNREAD = 'x'.code.toByte()

            /** Eight ones are longer than padding may be (RFC 7541 §5.2): never a valid string. */
            const val ALL_ONES: Byte = -1

            /** Codes of five zeros: no string of as many octets decodes to more. */
            const val SHORTEST_CODES: Byte = 0
        }
    }
}

/** What a recording has in the place of the header blocks this side sends. */
internal sealed interface BlocksWritten {
    object Off : BlocksWritten

    @OptIn(ExperimentalHttpApi::class)
    class On(
        val hiding: FieldHiding.On,
        private val factory: BufferFactory,
    ) : BlocksWritten {
        // The secret strings of the block, three numbers each: where its octets start and end in the block, and where what stands for
        // them starts in [shown].
        private val found = ArrayList<Int>()
        private var shown: PlatformBuffer = factory.allocate(256.bytes)

        fun begin() {
            found.clear()
            shown.position(0)
        }

        fun release() = shown.freeNativeMemory()

        /** The octets at `[from, to)` of the block are the string of [value] at `[start, end)`, in Huffman code or not. */
        fun secret(
            from: Int,
            to: Int,
            value: ReadBuffer,
            start: Int,
            end: Int,
            huffman: Owed,
        ) {
            if (from == to) return
            val text = hiding.shown(value, start, end)
            ensure(to - from)
            found.add(from)
            found.add(to)
            found.add(shown.position())
            if (huffman == Owed.Yes) Huffman.encode(text, shown) else for (c in text) shown.writeByte(c.code.toByte())
        }

        /** The octets at `[from, to)` of the block were just written to [out], at [at] of its buffer. */
        fun written(
            out: Outlet,
            from: Int,
            to: Int,
            at: Int,
        ) {
            for (i in found.indices step 3) {
                val first = maxOf(from, found[i])
                val end = minOf(to, found[i + 1])
                if (first < end) out.wroteAs(at + first - from, at + end - from, shown, found[i + 2] + first - found[i])
            }
        }

        private fun ensure(octets: Int) {
            if (shown.remaining() >= octets) return
            val used = shown.position()
            val grown = factory.allocate(maxOf(shown.capacity * 2, used + octets).bytes)
            for (i in 0 until used) grown[i] = shown[i]
            grown.position(used)
            shown.freeNativeMemory()
            shown = grown
        }
    }
}

/** No bytes are offered. */
private object Unoffered : Inlet {
    override val bytes: ReadBuffer get() = ReadBuffer.EMPTY_BUFFER

    override fun keep(length: Int): ByteSegments = throw NoBlockOffered()

    override fun keep(
        length: Int,
        credit: Credit,
    ): ByteSegments = throw NoBlockOffered()
}

/** A recorded block was asked to keep bytes while nothing was offered. */
internal class NoBlockOffered : IllegalStateException()

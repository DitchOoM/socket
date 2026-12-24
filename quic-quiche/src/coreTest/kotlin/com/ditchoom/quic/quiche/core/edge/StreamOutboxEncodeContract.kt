package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.MalformedTextException
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.UnsafeMemory
import com.ditchoom.buffer.Utf8
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.codec.EncodeContext
import com.ditchoom.buffer.codec.Encoder
import com.ditchoom.buffer.codec.WireSize
import com.ditchoom.buffer.deterministic
import com.ditchoom.buffer.managed
import com.ditchoom.quic.QuicStreamId
import com.ditchoom.quic.quiche.core.stream.WriteEnd
import com.ditchoom.quic.quiche.core.testing.ByteSink
import com.ditchoom.quic.quiche.core.testing.HandClock
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertSame

/**
 * A value sent on a stream is encoded in place into its send queue's memory, its encoder run once: into the open
 * chunk, then on into fresh chunks. The test plays the loop and quiche, reading the head's memory by address;
 * the forced interleavings run the loop from inside the encoder, while the value is half written.
 */
abstract class StreamOutboxEncodeContract {
    @Test
    fun aValueEncodedAtEveryStartOffsetWithinAChunkArrivesByteExact() {
        val wire = Framed.bytesOf(TEXT)
        withOutbox { outbox ->
            assertSame(Queued.All, outbox.place(TEXT, Framed, WriteEnd.More))
            assertContentEquals(wire, drain(outbox), "the value with no open chunk")
        }
        for (left in 0 until OUTBOX_COPY_CHUNK) {
            withOutbox { outbox ->
                val before = filledTo(outbox, left)
                assertSame(Queued.All, outbox.place(TEXT, Framed, WriteEnd.More))
                assertSame(Queued.All, outbox.place(TEXT, Framed, WriteEnd.More))
                assertContentEquals(wire + wire, drain(outbox, skipping = before), "the values encoded $left bytes before the chunk's end")
            }
        }
    }

    @Test
    fun theLoopReadsNothingOfAValueThatJoinsTheOpenChunkBeforeItsEncoderReturns() =
        withOutbox { outbox ->
            val before = ByteArray(FEW) { it.toByte() }
            outbox.queue(heap(before), 0, WriteEnd.More)
            val seen = ArrayList<ByteArray>()
            val value = Interleaving(VALUE) { seen += drain(outbox) }
            assertSame(Queued.All, outbox.place(Unit, value, WriteEnd.More))
            assertEquals(1, value.ran, "the value joined the open chunk, encoded once")
            assertContentEquals(before, seen.single(), "the loop, mid-encode, read the bytes before the value and nothing of it")
            assertContentEquals(value.bytes(), drain(outbox))
        }

    @Test
    fun anEncoderThatThrowsInTheOpenChunkLeavesItAsItWas() =
        withOutbox { outbox ->
            val before = ByteArray(FEW) { it.toByte() }
            outbox.queue(heap(before), 0, WriteEnd.More)
            val failure = IllegalStateException("the encoder's own")
            assertSame(failure, assertFailsWith<IllegalStateException> { outbox.place(Unit, Refusing(failure), WriteEnd.Finish) })
            assertSame(OutboxState.Open, outbox.stateNow())
            assertSame(Queued.All, outbox.place(TEXT, Framed, WriteEnd.More))
            assertContentEquals(before + Framed.bytesOf(TEXT), drain(outbox))
        }

    @Test
    fun aValuePastTheBoundGetsAChunkOfItsOwnAndTheValuesAfterItFollowIt() =
        withOutbox { outbox ->
            outbox.place(TEXT, Framed, WriteEnd.More)
            val large = Filler(OUTBOX_CAPACITY + 1, WireSize.atLeast(ByteCount.ZERO))
            assertSame(Queued.All, outbox.place(Unit, large, WriteEnd.More))
            val first = drain(outbox)
            assertSame(Queued.All, outbox.place(TEXT, Framed, WriteEnd.Finish))
            val wire = Framed.bytesOf(TEXT)
            assertContentEquals(wire + ByteArray(OUTBOX_CAPACITY + 1) { it.toByte() } + wire, first + drain(outbox))
        }

    @Test
    fun aValueIsTakenWholeWhileTheQueueIsUnderItsBoundAndRefusedOnceItIsNot() =
        withOutbox { outbox ->
            outbox.queue(heap(ByteArray(OUTBOX_CAPACITY - FEW)), 0, WriteEnd.More)
            assertSame(
                Queued.All,
                outbox.place(Unit, Filler(OUTBOX_CAPACITY / 2), WriteEnd.More),
                "under the bound, a value past it is taken",
            )
            assertSame(Queued.Part, outbox.place(Unit, Filler(1), WriteEnd.More), "past the bound, nothing is taken")
            assertEquals(OUTBOX_CAPACITY - FEW + OUTBOX_CAPACITY / 2, drain(outbox).size)
            assertSame(Queued.All, outbox.place(Unit, Filler(1), WriteEnd.More))
        }

    @Test
    fun aValuePastTheMostIsTooLargeAndNothingOfItIsQueued() =
        withOutbox { outbox ->
            val before = ByteArray(filledTo(outbox, FEW)) { FILL }
            val placed = outbox.place(Unit, Filler(VALUE_MAX_BYTES + 1, WireSize.atLeast(ByteCount.ZERO)), WriteEnd.Finish)
            assertEquals(VALUE_MAX_BYTES + 1, assertIs<Placed.TooLarge>(placed).needed)
            assertSame(OutboxState.Open, outbox.stateNow())
            assertSame(Queued.All, outbox.place(TEXT, Framed, WriteEnd.More))
            assertContentEquals(before + Framed.bytesOf(TEXT), drain(outbox))
        }

    @Test
    fun theQueueIsUntouchedWhenTheCodecsTextPolicyRefuses() {
        for (left in 0 until 8) {
            withOutbox { outbox ->
                val before = ByteArray(filledTo(outbox, left)) { FILL }
                assertFailsWith<MalformedTextException.UnpairedSurrogate>("$left bytes before the chunk's end") {
                    outbox.place("ab\uD800c", FramedWith(Utf8.Strict), WriteEnd.More)
                }
                assertSame(Queued.All, outbox.place(TEXT, Framed, WriteEnd.More))
                assertContentEquals(before + Framed.bytesOf(TEXT), drain(outbox))
            }
        }
    }

    @Test
    fun aLenientTextPolicyQueuesTheReplacementCharacterByteExact() {
        val replaced =
            byteArrayOf(0, 6, 'a'.code.toByte(), 'b'.code.toByte(), 0xEF.toByte(), 0xBF.toByte(), 0xBD.toByte(), 'c'.code.toByte())
        for (left in 0 until 8) {
            withOutbox { outbox ->
                val before = ByteArray(filledTo(outbox, left)) { FILL }
                assertSame(Queued.All, outbox.place("ab\uD800c", FramedWith(Utf8.Lenient), WriteEnd.More))
                assertContentEquals(before + replaced, drain(outbox), "$left bytes before the chunk's end")
            }
        }
    }

    @Test
    fun primitivesEncodedAtEveryStartOffsetWithinAChunkArriveByteExact() {
        val wire = Primitives.bytes()
        for (left in 0 until 2 * Primitives.SIZE) {
            withOutbox { outbox ->
                val before = filledTo(outbox, left)
                assertSame(Queued.All, outbox.place(Unit, Primitives, WriteEnd.More))
                assertContentEquals(wire, drain(outbox, skipping = before), "the value encoded $left bytes before the chunk's end")
            }
        }
    }

    /** [size] bytes counting up from zero, its size found by encoding; halfway it runs [midway], once per encode. */
    internal class Interleaving(
        private val size: Int,
        private val midway: () -> Unit,
    ) : Encoder<Unit> {
        var ran = 0

        fun bytes(): ByteArray = ByteArray(size) { it.toByte() }

        override fun encode(
            buffer: WriteBuffer,
            value: Unit,
            context: EncodeContext,
        ) {
            ran++
            for (i in 0 until size) {
                if (i == size / 2) midway()
                buffer.writeByte(i.toByte())
            }
        }

        override fun wireSize(
            value: Unit,
            context: EncodeContext,
        ): WireSize = WireSize.atLeast(ByteCount.ZERO)
    }

    /**
     * An outbox over unpooled native memory: a chunk is the size asked for, not a larger one another test left in the
     * network pool, so the offsets the tests place values at are the ones they mean.
     */
    internal fun withOutbox(body: (StreamOutbox) -> Unit) {
        val outbox =
            StreamOutbox(
                TestOutboxHost(BufferFactory.deterministic(), OUTBOX_COPY_CHUNK),
                QuicStreamId(0),
                SenderGate(HandClock().clocks()),
            )
        try {
            body(outbox)
        } finally {
            outbox.letGo()
        }
    }

    /** The loop and quiche: takes every byte that waits, in order, by address; the first [skipping] are taken unread. */
    internal fun drain(
        outbox: StreamOutbox,
        skipping: Int = 0,
    ): ByteArray {
        val out = ByteSink()
        assertEquals(GateEntry.In, outbox.loopEnters())
        try {
            while (true) {
                val piece = outbox.headPiece()
                if (piece == 0) break
                val at = outbox.headAddress()
                val from = (skipping - outbox.headAt()).coerceIn(0, piece.toLong()).toInt()
                for (i in from until piece) out.write(UnsafeMemory.getByte(at + i).toInt())
                outbox.handed(piece)
            }
        } finally {
            outbox.loopLeaves()
        }
        return out.toByteArray()
    }

    /**
     * Opens a chunk and fills it until [left] bytes of its room remain, whatever size the pool gave it; answers the bytes
     * queued, each [FILL].
     */
    internal fun filledTo(
        outbox: StreamOutbox,
        left: Int,
    ): Int {
        assertSame(Queued.All, outbox.queue(heap(ByteArray(1) { FILL }), 0, WriteEnd.More))
        val more = outbox.openRoom() - left
        if (more > 0) assertSame(Queued.All, outbox.queue(heap(ByteArray(more) { FILL }), 0, WriteEnd.More))
        assertEquals(left, outbox.openRoom(), "the open chunk's room")
        return 1 + maxOf(more, 0)
    }

    internal fun heap(of: ByteArray) = BufferFactory.managed().wrap(of)

    internal companion object {
        /** One-, two-, three- and four-byte UTF-8 sequences, so one straddles any boundary the value is placed across. */
        const val TEXT = "aé€𝄞bcé€𝄞"
        const val FILL: Byte = 0x55
        const val FEW = 10
        const val VALUE = 20
    }
}

/** A short, an int, a long and a byte, big-endian, each straddling a chunk's end at some start offset. */
internal object Primitives : Encoder<Unit> {
    const val SIZE = Short.SIZE_BYTES + Int.SIZE_BYTES + Long.SIZE_BYTES + 1

    fun bytes(): ByteArray =
        byteArrayOf(0x12, 0x34) + byteArrayOf(0x56, 0x78, 0x9A.toByte(), 0xBC.toByte()) +
            byteArrayOf(0x01, 0x23, 0x45, 0x67, 0x89.toByte(), 0xAB.toByte(), 0xCD.toByte(), 0xEF.toByte()) + byteArrayOf(0x7F)

    override fun encode(
        buffer: WriteBuffer,
        value: Unit,
        context: EncodeContext,
    ) {
        buffer.writeShort(0x1234)
        buffer.writeInt(0x56789ABC)
        buffer.writeLong(0x0123456789ABCDEF)
        buffer.writeByte(0x7F)
    }

    override fun wireSize(
        value: Unit,
        context: EncodeContext,
    ): WireSize = WireSize.atLeast(ByteCount.ZERO)
}

/** A caller's buffer, written whole. */
internal object Carried : Encoder<ReadBuffer> {
    override fun encode(
        buffer: WriteBuffer,
        value: ReadBuffer,
        context: EncodeContext,
    ) = buffer.write(value)

    override fun wireSize(
        value: ReadBuffer,
        context: EncodeContext,
    ): WireSize = WireSize.atLeast(ByteCount.ZERO)
}

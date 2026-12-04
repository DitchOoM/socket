package com.ditchoom.socket.quic.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.UnsafeMemory
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.codec.EncodeContext
import com.ditchoom.buffer.codec.Encoder
import com.ditchoom.buffer.codec.WireSize
import com.ditchoom.buffer.managed
import com.ditchoom.socket.quic.Bytes
import com.ditchoom.socket.quic.QuicStreamId
import com.ditchoom.socket.quic.core.stream.WriteEnd
import java.io.ByteArrayOutputStream
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame

/**
 * A value sent on a stream is encoded in place into its send queue's memory: into the open chunk when it fits, else
 * rolled back and encoded into a fresh chunk, its own past [OUTBOX_CAPACITY]. The test plays the loop and quiche, reading
 * the head's memory by address; the forced interleavings run the loop from inside the encoder, while the value is half
 * written.
 */
class StreamOutboxEncodeTests {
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
    fun theLoopReadsNothingOfAValueRolledBackOutOfTheOpenChunkOrOfItsFreshChunkBeforeItsEncoderReturns() =
        withOutbox { outbox ->
            val before = ByteArray(filledTo(outbox, FEW)) { FILL }
            val seen = ArrayList<ByteArray>()
            val value = Interleaving(VALUE) { seen += drain(outbox) }
            assertSame(Queued.All, outbox.place(Unit, value, WriteEnd.More))
            assertEquals(2, value.ran, "the value outgrew the open chunk and was encoded again into a fresh one")
            assertContentEquals(before, seen[0], "mid-encode into the open chunk, the loop read the bytes before the value")
            assertEquals(0, seen[1].size, "mid-encode into the fresh chunk, the loop read nothing")
            assertContentEquals(value.bytes(), drain(outbox), "the rolled-back bytes never reached the loop")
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
            val large = Filler(OUTBOX_CAPACITY + 1, WireSize.BackPatch)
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
    fun bytesFillTheOpenChunkAndGoOnInANewOneWholeAndNeverMoved() =
        withOutbox { outbox ->
            val before = ByteArray(filledTo(outbox, FEW)) { FILL }
            val bytes = ByteArray(VALUE) { it.toByte() }
            val source = heap(bytes)
            assertSame(Queued.All, outbox.place(source, Bytes, WriteEnd.More))
            assertEquals(0, source.position(), "the caller's buffer did not move")
            assertSame(Queued.All, outbox.place(source, Bytes, WriteEnd.Finish))
            assertEquals(before.size + 2L * VALUE, (outbox.stateNow() as OutboxState.FinishAsked).at, "our FIN follows the last")
            assertContentEquals(before + bytes + bytes, drain(outbox))
        }

    @Test
    fun bytesPastTheBoundGetAChunkOfTheirOwn() =
        withOutbox { outbox ->
            outbox.place(TEXT, Framed, WriteEnd.More)
            val bytes = ByteArray(OUTBOX_CAPACITY + 1) { (it * 3).toByte() }
            assertSame(Queued.All, outbox.place(heap(bytes), Bytes, WriteEnd.More))
            val first = drain(outbox)
            assertSame(Queued.All, outbox.place(TEXT, Framed, WriteEnd.More))
            val wire = Framed.bytesOf(TEXT)
            assertContentEquals(wire + bytes + wire, first + drain(outbox))
        }

    @Test
    fun bytesAreTakenWholeWhileTheQueueIsUnderItsBoundAndNoneOnceItIsNot() =
        withOutbox { outbox ->
            outbox.queue(heap(ByteArray(OUTBOX_CAPACITY - FEW)), 0, WriteEnd.More)
            assertSame(Queued.All, outbox.place(heap(ByteArray(OUTBOX_CAPACITY / 2)), Bytes, WriteEnd.More))
            val refused = heap(ByteArray(1))
            assertSame(Queued.Part, outbox.place(refused, Bytes, WriteEnd.More), "past the bound, nothing is taken")
            assertEquals(0, refused.position())
            assertEquals(OUTBOX_CAPACITY - FEW + OUTBOX_CAPACITY / 2, drain(outbox).size)
        }

    /** [size] bytes counting up from zero, its size found by encoding; halfway it runs [midway], once per encode. */
    private class Interleaving(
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
        ): WireSize = WireSize.BackPatch
    }

    /**
     * An outbox over unpooled native memory: a chunk is the size asked for, not a larger one another test left in the
     * network pool, so the offsets the tests place values at are the ones they mean.
     */
    private fun withOutbox(body: (StreamOutbox) -> Unit) {
        val outbox = StreamOutbox(TestOutboxHost(BufferFactory.Default), QuicStreamId(0), SenderGate())
        try {
            body(outbox)
        } finally {
            outbox.letGo()
        }
    }

    /** The loop and quiche: takes every byte that waits, in order, by address; the first [skipping] are taken unread. */
    private fun drain(
        outbox: StreamOutbox,
        skipping: Int = 0,
    ): ByteArray {
        val out = ByteArrayOutputStream()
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
    private fun filledTo(
        outbox: StreamOutbox,
        left: Int,
    ): Int {
        assertSame(Queued.All, outbox.queue(heap(ByteArray(1) { FILL }), 0, WriteEnd.More))
        val more = outbox.openRoom() - left
        if (more > 0) assertSame(Queued.All, outbox.queue(heap(ByteArray(more) { FILL }), 0, WriteEnd.More))
        assertEquals(left, outbox.openRoom(), "the open chunk's room")
        return 1 + maxOf(more, 0)
    }

    private fun heap(of: ByteArray) = BufferFactory.managed().wrap(of)

    private companion object {
        /** One-, two-, three- and four-byte UTF-8 sequences, so one straddles any boundary the value is placed across. */
        const val TEXT = "aé€𝄞bcé€𝄞"
        const val FILL: Byte = 0x55
        const val FEW = 10
        const val VALUE = 20
    }
}

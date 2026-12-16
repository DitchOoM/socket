package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.codec.EncodeContext
import com.ditchoom.buffer.codec.Encoder
import com.ditchoom.buffer.codec.WireSize
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.buffer.writeBytes
import com.ditchoom.buffer.writeText
import com.ditchoom.quic.Bytes
import com.ditchoom.quic.quiche.core.edge.StreamOutboxEncodeContract.Companion.FEW
import com.ditchoom.quic.quiche.core.edge.StreamOutboxEncodeContract.Companion.FILL
import com.ditchoom.quic.quiche.core.edge.StreamOutboxEncodeContract.Companion.TEXT
import com.ditchoom.quic.quiche.core.edge.StreamOutboxEncodeContract.Companion.VALUE
import com.ditchoom.quic.quiche.core.stream.WriteEnd
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame

/**
 * A value that outgrows the open chunk goes on into fresh chunks, encoded once, and its chunks are published together
 * when the encoder returns.
 */
class StreamOutboxEncodeTests : StreamOutboxEncodeContract() {
    @Test
    fun theLoopReadsNothingOfAValueContinuedIntoAFreshChunkBeforeItsEncoderReturns() =
        withOutbox { outbox ->
            val before = ByteArray(filledTo(outbox, FEW)) { FILL }
            val seen = ArrayList<ByteArray>()
            val value = Interleaving(VALUE) { seen += drain(outbox) }
            assertSame(Queued.All, outbox.place(Unit, value, WriteEnd.More))
            assertEquals(1, value.ran, "the value went on into a fresh chunk, encoded once")
            assertContentEquals(before, seen.single(), "mid-encode, the loop read the bytes before the value and nothing of it")
            assertContentEquals(value.bytes(), drain(outbox))
        }

    @Test
    fun aLengthPatchedIntoTheOpenChunkAfterABodyAcrossFreshChunksLandsBeforeTheLoopReadsIt() =
        withOutbox { outbox ->
            val before = ByteArray(filledTo(outbox, 1)) { FILL }
            val long = "é".repeat(3 * OUTBOX_COPY_CHUNK / 2 / 2) + "x"
            val seen = ArrayList<ByteArray>()
            val patching = Patching(long) { seen += drain(outbox) }
            assertSame(Queued.All, outbox.place(Unit, patching, WriteEnd.Finish))
            assertContentEquals(before, seen.single(), "with the body written and the length not yet, the loop read nothing of the value")
            assertContentEquals(Framed.bytesOf(long), drain(outbox))
        }

    @Test
    fun anEncoderThatThrowsAfterGoingOnIntoFreshChunksLeavesTheQueueAsItWas() =
        withOutbox { outbox ->
            val before = ByteArray(filledTo(outbox, FEW)) { FILL }
            val failure = IllegalStateException("the encoder's own")
            val thrown = assertFailsWith<IllegalStateException> { outbox.place(Unit, FailingLate(failure), WriteEnd.Finish) }
            assertSame(failure, thrown)
            assertSame(OutboxState.Open, outbox.stateNow())
            assertSame(Queued.All, outbox.place(TEXT, Framed, WriteEnd.More))
            assertContentEquals(before + Framed.bytesOf(TEXT), drain(outbox), "the next value joined where the failed one began")
        }

    /** Encoded once, so a caller's buffer the encoder takes is read once, and none of it is lost. */
    @Test
    fun aBufferWrittenAcrossTheChunksEndArrivesByteExactFromHeapOrNativeMemory() {
        val payload = ByteArray(3 * FEW) { (it * 7).toByte() }
        for (source in listOf(BufferFactory.managed(), BufferPool.io)) {
            for (left in 0 until payload.size + 2) {
                withOutbox { outbox ->
                    val before = filledTo(outbox, left)
                    val from = source.allocate(payload.size.bytes).also { it.writeBytes(payload) }
                    from.resetForRead()
                    assertSame(Queued.All, outbox.place(from, Carried, WriteEnd.More))
                    assertEquals(from.limit(), from.position(), "the source was moved past what was taken")
                    assertEquals(payload.size, from.limit(), "the source's limit was never moved")
                    assertContentEquals(payload, drain(outbox, skipping = before), "$source, $left bytes before the chunk's end")
                    // The outbox copies what it is given: the buffer stays the caller's, and a pooled one goes back.
                    from.freeNativeMemory()
                }
            }
        }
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
    fun bytesFromNativeMemoryAcrossTheChunksEndArriveWholeAndNeverMoved() {
        val payload = ByteArray(3 * FEW) { (it * 5).toByte() }
        for (left in listOf(0, 1, FEW, payload.size, payload.size + 1)) {
            withOutbox { outbox ->
                val before = filledTo(outbox, left)
                val source = BufferPool.io.allocate((payload.size + 2).bytes)
                source.writeBytes(byteArrayOf(9) + payload + byteArrayOf(9))
                source.position(1)
                source.setLimit(1 + payload.size)
                assertSame(Queued.All, outbox.place(source, Bytes, WriteEnd.More))
                assertEquals(1, source.position(), "the caller's buffer did not move")
                assertEquals(1 + payload.size, source.limit())
                assertContentEquals(payload, drain(outbox, skipping = before), "$left bytes before the chunk's end")
                source.freeNativeMemory()
            }
        }
    }

    @Test
    fun bytesPastTheBoundArriveWholeBetweenTheValuesAroundThem() =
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

    /** [Framed]'s [text], its length patched in after the body; between the two it runs [midway]. */
    private class Patching(
        private val text: String,
        private val midway: () -> Unit,
    ) : Encoder<Unit> {
        override fun encode(
            buffer: WriteBuffer,
            value: Unit,
            context: EncodeContext,
        ) {
            val start = buffer.position()
            buffer.writeShort(0)
            buffer.writeText(text)
            val end = buffer.position()
            midway()
            buffer.position(start)
            buffer.writeShort((end - start - 2).toShort())
            buffer.position(end)
        }

        override fun wireSize(
            value: Unit,
            context: EncodeContext,
        ): WireSize = WireSize.atLeast(ByteCount.ZERO)
    }

    /** Writes two chunks' worth of bytes, then throws [failure]. */
    private class FailingLate(
        private val failure: Exception,
    ) : Encoder<Unit> {
        override fun encode(
            buffer: WriteBuffer,
            value: Unit,
            context: EncodeContext,
        ) {
            repeat(2 * OUTBOX_COPY_CHUNK) { buffer.writeByte(1) }
            throw failure
        }

        override fun wireSize(
            value: Unit,
            context: EncodeContext,
        ): WireSize = WireSize.atLeast(ByteCount.ZERO)
    }
}

package com.ditchoom.socket.quic.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.codec.EncodeContext
import com.ditchoom.buffer.codec.Encoder
import com.ditchoom.buffer.codec.WireSize
import com.ditchoom.buffer.managed
import com.ditchoom.socket.quic.core.edge.StreamOutboxEncodeContract.Companion.FEW
import com.ditchoom.socket.quic.core.edge.StreamOutboxEncodeContract.Companion.FILL
import com.ditchoom.socket.quic.core.edge.StreamOutboxEncodeContract.Companion.TEXT
import com.ditchoom.socket.quic.core.edge.StreamOutboxEncodeContract.Companion.VALUE
import com.ditchoom.socket.quic.core.stream.WriteEnd
import com.ditchoom.socket.quic.network
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame

/** [ValuePlacing.Rollback]: a value that outgrows the open chunk is rolled back and encoded again into a fresh chunk. */
class StreamOutboxRollbackEncodeTests : StreamOutboxEncodeContract(ValuePlacing.Rollback) {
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
}

/**
 * [ValuePlacing.Continue]: a value that outgrows the open chunk goes on into fresh chunks, encoded once, and its chunks
 * are published together when the encoder returns.
 */
class StreamOutboxContinueEncodeTests : StreamOutboxEncodeContract(ValuePlacing.Continue) {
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

    /**
     * Encoded once, so a caller's buffer the encoder takes is read once. (Rollback encodes such a value again after the
     * first pass moved the buffer to its limit, and queues it empty: this test fails under [ValuePlacing.Rollback].)
     */
    @Test
    fun aBufferWrittenAcrossTheChunksEndArrivesByteExactFromHeapOrNativeMemory() {
        val payload = ByteArray(3 * FEW) { (it * 7).toByte() }
        for (source in listOf(BufferFactory.managed(), BufferFactory.network())) {
            for (left in 0 until payload.size + 2) {
                withOutbox { outbox ->
                    val before = filledTo(outbox, left)
                    val from = source.allocate(payload.size).also { it.writeBytes(payload) }
                    from.resetForRead()
                    assertSame(Queued.All, outbox.place(from, Carried, WriteEnd.More))
                    assertEquals(from.limit(), from.position(), "the source was moved past what was taken")
                    assertEquals(payload.size, from.limit(), "the source's limit was never moved")
                    assertContentEquals(payload, drain(outbox, skipping = before), "$source, $left bytes before the chunk's end")
                }
            }
        }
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
            buffer.writeString(text, com.ditchoom.buffer.Charset.UTF8)
            val end = buffer.position()
            midway()
            buffer.position(start)
            buffer.writeShort((end - start - 2).toShort())
            buffer.position(end)
        }

        override fun wireSize(
            value: Unit,
            context: EncodeContext,
        ): WireSize = WireSize.BackPatch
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
        ): WireSize = WireSize.BackPatch
    }
}

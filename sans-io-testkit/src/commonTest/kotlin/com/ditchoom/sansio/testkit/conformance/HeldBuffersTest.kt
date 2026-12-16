package com.ditchoom.sansio.testkit.conformance

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.ReadWriteBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.buffer.pool.ThreadingMode
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

private const val PIECE_BUFFER = 1024

private fun message(length: Int): ReadBuffer {
    val b = BufferFactory.managed().allocate(length.bytes)
    repeat(length) { b.writeByte(0) }
    b.resetForRead()
    return b
}

/** A machine that takes its buffers from a pool of [HeldBuffers] and keeps them until the case ends. */
private fun heldBytes(
    coalesces: Boolean,
    gives: Boolean = true,
    keptOnPurpose: MutableList<ReadWriteBuffer> = ArrayList(),
) = object : ConformanceTable<Int>("held") {
    override val cases: List<Case<Int>> = listOf(Case(CaseId.Rfc(0, "held", "a 200 byte message"), script { peer(message(200)) }, 200))

    // One pooled buffer is the base; the message may be held twice over.
    override val heldBudget get() = HeldBudget(base = PIECE_BUFFER.toLong(), perByte = 2)

    override fun observe(
        case: Case<Int>,
        steps: List<Step>,
    ): Int {
        val pool =
            BufferPool(ThreadingMode.SingleThreaded, maxPoolSize = 0, defaultBufferSize = PIECE_BUFFER.bytes, factory = HeldBuffers())
        var held = pool.allocate(PIECE_BUFFER.bytes)
        var total = 0
        val all = ArrayList<ReadWriteBuffer>()
        for (step in steps) {
            if (step !is Step.Peer) continue
            val n = step.bytes.remaining()
            total += n
            if (!coalesces) all += pool.allocate(PIECE_BUFFER.bytes)
        }
        if (gives) {
            held.freeIfNeeded()
            all.forEach { it.freeIfNeeded() }
        } else {
            // The machine under test is the one that forgets; the test keeps the handles to give them back after its assertion.
            keptOnPurpose += held
            keptOnPurpose += all
        }
        return total
    }
}

/** The held-bytes check fails a machine that keeps a buffer for each piece, and a machine that never gives its buffers back. */
class HeldBuffersTest {
    @Test
    fun aMachineThatHoldsOneBufferHoweverTheInputIsCutHoldsItsBudgetAtEverySplit() {
        heldBytes(coalesces = true).everyCaseHoldsAtEverySplit()
    }

    @Test
    fun aMachineThatKeepsABufferForEachPieceFailsTheByteByByteRunWithBothNumbers() {
        val text = assertFailsWith<AssertionError> { heldBytes(coalesces = false).everyCaseHoldsAtEverySplit() }.message.orEmpty()
        assertTrue("at Split.ByteByByte: held ${201 * PIECE_BUFFER} bytes" in text, text)
        assertTrue("over its budget of ${PIECE_BUFFER + 2 * 200}" in text, text)
    }

    @Test
    fun aMachineThatDoesNotGiveItsBuffersBackFailsAtTheEnd() {
        val kept = ArrayList<ReadWriteBuffer>()
        val text =
            assertFailsWith<AssertionError> {
                heldBytes(
                    coalesces = true,
                    gives = false,
                    keptOnPurpose = kept,
                ).everyCaseHoldsAtEverySplit()
            }.message.orEmpty()
        try {
            assertTrue("not given back at the end" in text, text)
        } finally {
            // wasm's linear memory is not garbage collected: what the forgetful machine kept goes back once the test has seen it.
            kept.forEach { it.freeIfNeeded() }
        }
    }
}

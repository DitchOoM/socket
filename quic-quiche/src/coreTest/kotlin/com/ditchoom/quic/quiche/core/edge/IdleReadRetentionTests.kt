package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.BufferWrapper
import com.ditchoom.buffer.InternalBufferApi
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.deterministic
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * What the idle read buffers keep, counted in buffers the bank holds rather than in a platform's memory figure, so it runs
 * on every target (Kotlin/Native's allocator and ART's have no counter a test can read): however many connections finished a
 * stream, the process keeps at most [IdleReadBank.SLOTS], and frees the rest.
 */
class IdleReadRetentionTests {
    private class Counting(
        private val inner: BufferFactory,
    ) {
        var made = 0
        var freed = 0

        fun answer(size: Int): ReadAnswer.Data {
            made++
            val buffer: PlatformBuffer = inner.allocate(size.bytes)
            return ReadAnswer.Data(CountedFree(buffer) { freed++ })
        }

        val live get() = made - freed
    }

    @Test
    fun manyConnectionsThatFinishedAStreamLeaveAtMostTheBanksSlots() {
        val counting = Counting(BufferFactory.deterministic())
        val bank = IdleReadBank(slotBits = 3)
        repeat(5_000) {
            // One connection's stream read a buffer and ended without handing it to its caller.
            val answer = bank.claimData(2_048) ?: counting.answer(2_048)
            if (!bank.park(answer)) answer.buffer.freeNativeMemory()
        }
        // Sequentially one buffer goes round: the bank never needed a second.
        assertEquals(1, counting.made)
        assertEquals(1, counting.live)
        bank.drain()
        assertEquals(0, counting.live)
    }

    @Test
    fun readsAllInFlightTogetherLeaveOnlyTheSlotsOnceTheyEnd() {
        val counting = Counting(BufferFactory.deterministic())
        val bank = IdleReadBank(slotBits = 3)
        val inFlight = List(5_000) { bank.claimData(2_048) ?: counting.answer(2_048) }
        assertEquals(5_000, counting.live)
        inFlight.forEach { if (!bank.park(it)) it.buffer.freeNativeMemory() }
        assertEquals(8, counting.live, "5,000 reads ended; the bank keeps its 8 slots and frees the rest")
        assertEquals(8, bank.held(), "the bank says how many it keeps, so a test can name them")
        bank.drain()
        assertEquals(0, counting.live, "draining frees what is kept")
    }

    @Test
    fun aKeptBufferTooSmallForTheNextReadIsFreedAndNeverHandedOut() {
        val counting = Counting(BufferFactory.deterministic())
        val bank = IdleReadBank(slotBits = 1)
        val small = counting.answer(1_024)
        assertTrue(bank.park(small))
        assertNull(bank.claimData(4_096))
        assertEquals(0, counting.live, "the small buffer was freed when a larger one was asked for")
    }

    @Test
    fun aBufferKeptIsTheOneTheNextReadTakes() {
        val counting = Counting(BufferFactory.deterministic())
        val bank = IdleReadBank(slotBits = 1)
        val kept = counting.answer(4_096)
        assertTrue(bank.park(kept))
        assertSame(kept, assertNotNull(bank.claimData(2_048)))
        assertNull(bank.claimData(2_048))
    }
}

private fun IdleReadBank.claimData(capacity: Int): ReadAnswer.Data? = claim(capacity) as? ReadAnswer.Data

/** A buffer that reports its free once. */
@OptIn(InternalBufferApi::class)
private class CountedFree(
    private val inner: PlatformBuffer,
    private val onFree: () -> Unit,
) : PlatformBuffer by inner,
    BufferWrapper {
    override fun wrapped(): PlatformBuffer = inner

    private var freed = false

    override fun freeNativeMemory() {
        if (!freed) {
            freed = true
            onFree()
            inner.freeNativeMemory()
        }
    }
}

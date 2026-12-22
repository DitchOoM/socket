package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.testshared.AllocationWindows
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The take and keep paths of the idle read bank allocate nothing: a stream's first read takes a resting buffer and a stream's end parks it again. */
class IdleBankAllocationTests {
    @Test
    fun takingAndParkingAnIdleBufferAllocatesNothing() {
        val bank = IdleReadBank(3)
        val kept = ReadAnswer.Data(BufferFactory.managed().allocate(16.bytes))
        assertTrue(bank.park(kept))
        repeat(WARM_UP) { cycle(bank) }
        val bytes = AllocationWindows.smallestOf { repeat(ROUNDS) { cycle(bank) } }
        // The smallest of the windows: a take or a park costing even 1 B would show as thousands in every one of them.
        assertTrue(bytes < SLACK, "$ROUNDS takes and parks allocated $bytes B")
        assertEquals(1, bank.resting())
    }

    private fun cycle(bank: IdleReadBank) {
        val taken = bank.claim(1)
        check(taken is ReadAnswer.Data) { "the buffer should rest in the bank" }
        check(bank.park(taken))
    }

    private companion object {
        const val WARM_UP = 20_000
        const val ROUNDS = 100_000
        const val SLACK = 1_000L
    }
}

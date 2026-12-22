package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The bank gives back what rested a whole period, in virtual time: no sleep, the timer is the test's clock. */
class IdleReadBankSweepTests {
    private class VirtualTimer {
        var due = Long.MAX_VALUE
        var armings = 0
        var now = 0L
        val timer =
            BankTimer.On { period ->
                due = now + period
                armings++
            }

        /** Moves time to [to]; fires [bank]'s sweep if the arming fell due. */
        fun advance(
            to: Long,
            bank: IdleReadBank,
        ) {
            now = to
            if (due <= now) {
                due = Long.MAX_VALUE
                bank.sweep()
            }
        }
    }

    private fun data() = ReadAnswer.Data(BufferFactory.managed().allocate(16.bytes))

    private fun IdleReadBank.held(): Int {
        var n = 0
        while (claim(1) is ReadAnswer.Data) n++
        return n
    }

    @Test
    fun aBurstOfBuffersGoesInTwoPeriodsOfQuiet() {
        val timer = VirtualTimer()
        val bank = IdleReadBank(4, timer = timer.timer)
        repeat(10) { assertTrue(bank.park(data())) }
        assertEquals(1, timer.armings, "the first park arms one sweep, the rest do not")
        val period = IdleReadBank.IDLE_PERIOD_NANOS
        timer.advance(period, bank)
        assertEquals(2, timer.armings, "buffers are still held: the next sweep is armed")
        timer.advance(2 * period, bank)
        assertEquals(2, timer.armings, "everything went: nothing is armed")
        assertEquals(0, bank.held(), "a whole period of quiet and then another: the bank holds nothing")
    }

    @Test
    fun aBufferUsedBetweenSweepsStays() {
        val timer = VirtualTimer()
        val bank = IdleReadBank(4, timer = timer.timer)
        val busy = data()
        assertTrue(bank.park(busy))
        val period = IdleReadBank.IDLE_PERIOD_NANOS
        timer.advance(period, bank)
        val taken = bank.claim(1)
        assertNotNull(taken as? ReadAnswer.Data, "the buffer is taken for a read")
        assertTrue(bank.park(taken))
        // It rested only since just now: the sweep marks it, and frees it a period later if it is still there.
        timer.advance(2 * period, bank)
        assertTrue(bank.claim(1) is ReadAnswer.Data, "a buffer parked again within the period is not freed by the sweep that sees it")
    }

    @Test
    fun aSweepNeverFreesWhatAClaimerHolds() {
        val timer = VirtualTimer()
        val bank = IdleReadBank(2, timer = timer.timer)
        val kept = data()
        assertTrue(bank.park(kept))
        timer.advance(IdleReadBank.IDLE_PERIOD_NANOS, bank)
        val taken = bank.claim(1) as ReadAnswer.Data
        timer.advance(10 * IdleReadBank.IDLE_PERIOD_NANOS, bank)
        // The claimer's buffer is still its own: still readable, not freed.
        taken.buffer.position(0)
        taken.buffer.writeByte(1)
        assertEquals(1, taken.buffer.position())
    }

    @Test
    fun aClosedBankFreesAndStaysEmpty() {
        val timer = VirtualTimer()
        val bank = IdleReadBank(3, timer = timer.timer)
        repeat(3) { bank.park(data()) }
        bank.close()
        assertEquals(0, bank.held())
        assertNull((bank.claim(1) as? ReadAnswer.Data))
        assertFalse(timer.due == 0L)
    }

    @Test
    fun aBankWithoutATimerIsNeverArmed() {
        val bank = IdleReadBank(2)
        assertTrue(bank.park(data()))
        assertTrue(bank.claim(1) is ReadAnswer.Data)
    }

    @Test
    fun aLoopThatGetsNoGrantWorksWithoutABank() {
        // The process hands out 256 slots between all loops' banks: ask until one gets none.
        val banks = ArrayList<IdleReadBank>()
        try {
            var none: IdleReadBank? = null
            while (none == null) {
                val bank = IdleReadBank.forLoop()
                banks.add(bank)
                if (!bank.park(data())) none = bank
            }
            // Nothing is kept, nothing is claimed, and a sweep and a close of it do nothing.
            assertTrue(none.claim(1) !is ReadAnswer.Data, "a bank without slots has nothing to give")
            none.sweep()
            none.close()
        } finally {
            banks.forEach { it.close() }
        }
    }

    @Test
    fun aBufferParkedInOneLoopsBankIsNotFoundInAnothers() {
        val a = IdleReadBank(3)
        val b = IdleReadBank(3)
        assertTrue(a.park(data()))
        assertTrue(b.claim(1) !is ReadAnswer.Data, "another loop's bank does not hold it")
        assertTrue(a.claim(1) is ReadAnswer.Data)
    }

    @Test
    fun theBanksOfAllLoopsNeverHoldMoreThanTheProcessBudget() {
        val banks = List(IdleReadBank.SLOTS) { IdleReadBank.forLoop() }
        try {
            var held = 0
            for (bank in banks) while (bank.park(data())) held++
            assertTrue(held <= IdleReadBank.SLOTS, "kept $held buffers, at most ${IdleReadBank.SLOTS} may rest")
        } finally {
            banks.forEach { it.close() }
        }
    }
}

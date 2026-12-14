package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * The race the bank must not lose: two loops claim the one kept buffer at once. Thread A has loaded it and is stopped
 * before its swap; thread B then takes it. A's swap must then fail, so the buffer has one holder. The cells are the
 * bank's seam ([IdleCells]); a swap that does not compare ([UncheckedCells]) is the deliberately broken variant, and
 * this test is red on it (it hands the buffer to both).
 */
class IdleReadBankInterleavingTest {
    @Test
    fun aSecondClaimerOfTheSameBufferGetsNothing() {
        val (a, b) = race(AtomicIdleCells(1)) { it }
        assertNotNull(b, "B took the kept buffer")
        assertNull(a, "A loaded the same buffer but B took it first: A must not get it too")
    }

    @Test
    fun theBrokenSwapHandsOneBufferToTwoHolders() {
        val (a, b) = race(AtomicIdleCells(1)) { UncheckedCells(it) }
        // Proves the harness: with a swap that does not compare, both claimers hold the buffer.
        assertNotNull(a)
        assertNotNull(b)
        assertSame(a.buffer, b.buffer)
    }

    @Test
    fun aBufferParkedAgainBeforeTheSwapIsTakenOnce() {
        val real = AtomicIdleCells(1)
        val gate = PausingCells(real)
        val bank = IdleReadBank(SLOT_BITS, gate)
        val kept = ReadAnswer.Data(BufferFactory.managed().allocate(8.bytes))
        assertTrue(bank.park(kept))
        val aGot = AtomicReference<ReadAnswer.Data?>()
        val a = Thread { aGot.set(bank.claimData(8)) }
        gate.pauseNextLoadOf(a)
        a.start()
        gate.awaitPaused()
        // B takes it, uses it, and gives it back: the slot holds the same object again, so A's swap legitimately takes it.
        val bGot = bank.claimData(8)
        assertSame(kept, bGot)
        assertTrue(bank.park(bGot!!))
        gate.resume()
        a.join(TIMEOUT_MS)
        assertSame(kept, aGot.get(), "A takes the buffer B gave back")
        assertNull(bank.claimData(8), "and nothing is left: the buffer was taken once")
    }

    /** Runs the race with [wrap] around the real cells; returns what A and B each claimed. */
    private fun race(
        real: IdleCells,
        wrap: (IdleCells) -> IdleCells,
    ): Pair<ReadAnswer.Data?, ReadAnswer.Data?> {
        val gate = PausingCells(wrap(real))
        val bank = IdleReadBank(SLOT_BITS, gate)
        assertTrue(bank.park(ReadAnswer.Data(BufferFactory.managed().allocate(8.bytes))))
        val aGot = AtomicReference<ReadAnswer.Data?>()
        val a = Thread { aGot.set(bank.claimData(8)) }
        gate.pauseNextLoadOf(a)
        a.start()
        gate.awaitPaused()
        val bGot = bank.claimData(8)
        gate.resume()
        a.join(TIMEOUT_MS)
        return aGot.get() to bGot
    }

    /** Stops [target] right after its next load of a kept buffer, until [resume]. */
    private class PausingCells(
        private val inner: IdleCells,
    ) : IdleCells by inner {
        @Volatile private var target: Thread? = null
        private val paused = CountDownLatch(1)
        private val go = CountDownLatch(1)

        fun pauseNextLoadOf(thread: Thread) {
            target = thread
        }

        fun awaitPaused() {
            if (!paused.await(TIMEOUT_MS, TimeUnit.MILLISECONDS)) fail("thread A never loaded the kept buffer")
        }

        fun resume() = go.countDown()

        override fun load(at: Int): Idle {
            val value = inner.load(at)
            if (value is ReadAnswer.Data && Thread.currentThread() === target) {
                target = null
                paused.countDown()
                go.await(TIMEOUT_MS, TimeUnit.MILLISECONDS)
            }
            return value
        }
    }

    /** The deliberately broken variant: a swap that does not check what the slot holds. */
    private class UncheckedCells(
        private val inner: IdleCells,
    ) : IdleCells by inner {
        override fun compareAndSet(
            at: Int,
            expected: Idle,
            new: Idle,
        ): Boolean {
            inner.exchange(at, new)
            return true
        }
    }

    private fun IdleReadBank.claimData(capacity: Int): ReadAnswer.Data? = claim(capacity) as? ReadAnswer.Data

    private companion object {
        const val SLOT_BITS = 0
        const val TIMEOUT_MS = 10_000L
    }
}

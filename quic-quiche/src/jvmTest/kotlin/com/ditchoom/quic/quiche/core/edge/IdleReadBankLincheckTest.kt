package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.BufferWrapper
import com.ditchoom.buffer.InternalBufferApi
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.quic.quiche.LincheckBudget
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Validate
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test

/**
 * The process's idle read buffers ([IdleReadBank]), model checked as the loops use it: any thread takes a buffer
 * ([cycle]: claim, hold, give back, or free when no slot is free) while another asks for a larger one ([cycleLarger]:
 * the kept smaller buffer is freed, not reused) and the process drains the bank ([drainBank]). The audit after each run:
 * no buffer was ever held by two holders at once, none was handed out after it was freed, and every buffer ever made
 * was freed exactly once once the bank is drained (none lost, none freed twice).
 */
class IdleReadBankLincheckTest {
    private val made = ArrayList<Counted>()
    private val bank = IdleReadBank(slotBits = 1)

    @Operation
    fun cycle() = use(SMALL)

    @Operation
    fun cycleLarger() = use(LARGE)

    @Operation
    fun drainBank() = bank.drain()

    private fun use(capacity: Int) {
        val answer = bank.claim(capacity) as? ReadAnswer.Data ?: ReadAnswer.Data(make(capacity))
        val buffer = answer.buffer as Counted
        buffer.hold()
        buffer.release()
        if (!bank.park(answer)) buffer.freeNativeMemory()
    }

    private fun make(capacity: Int): Counted =
        Counted(BufferFactory.managed().allocate(capacity.bytes)).also {
            synchronized(made) { made += it }
        }

    @Validate
    fun audit() {
        bank.drain()
        synchronized(made) {
            check(made.all { it.violations.get() == 0 }) { "a buffer was held twice at once or used after it was freed" }
            check(made.all { it.frees.get() == 1 }) { "a buffer was not freed exactly once: ${made.map { it.frees.get() }}" }
        }
    }

    @Test
    fun noBufferIsHeldTwiceLostOrFreedTwice() {
        ModelCheckingOptions()
            .sequentialSpecification(IdleReadBankSpec::class.java)
            .addCustomScenario {
                parallel {
                    thread {
                        actor(IdleReadBankLincheckTest::cycle)
                        actor(IdleReadBankLincheckTest::cycle)
                    }
                    thread {
                        actor(IdleReadBankLincheckTest::cycle)
                        actor(IdleReadBankLincheckTest::cycle)
                    }
                    thread {
                        actor(IdleReadBankLincheckTest::cycle)
                        actor(IdleReadBankLincheckTest::cycle)
                    }
                }
            }.addCustomScenario {
                parallel {
                    thread {
                        actor(IdleReadBankLincheckTest::cycle)
                        actor(IdleReadBankLincheckTest::cycleLarger)
                    }
                    thread {
                        actor(IdleReadBankLincheckTest::cycleLarger)
                        actor(IdleReadBankLincheckTest::cycle)
                    }
                    thread { actor(IdleReadBankLincheckTest::drainBank) }
                }
            }.threads(3)
            .actorsPerThread(2)
            .iterations(0)
            .invocationsPerIteration(LincheckBudget.scaled(5_000))
            .check(this::class)
    }

    /** A heap buffer that counts its frees and flags a second holder or a use after its free. */
    @OptIn(InternalBufferApi::class)
    private class Counted(
        private val inner: PlatformBuffer,
    ) : PlatformBuffer by inner,
        BufferWrapper {
        override fun wrapped(): PlatformBuffer = inner

        val frees = AtomicInteger()
        val violations = AtomicInteger()
        private val holders = AtomicInteger()

        fun hold() {
            if (holders.incrementAndGet() != 1 || frees.get() != 0) violations.incrementAndGet()
        }

        fun release() {
            holders.decrementAndGet()
        }

        override fun freeNativeMemory() {
            frees.incrementAndGet()
        }
    }

    private companion object {
        const val SMALL = 8
        const val LARGE = 16
    }
}

/** What every operation promises to a caller: nothing observable but that the audit holds. */
class IdleReadBankSpec {
    fun cycle() = Unit

    fun cycleLarger() = Unit

    fun drainBank() = Unit
}

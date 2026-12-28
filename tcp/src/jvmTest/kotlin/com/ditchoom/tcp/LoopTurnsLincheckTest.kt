@file:OptIn(com.ditchoom.io.InternalIoApi::class, com.ditchoom.sansio.ExperimentalSansIoApi::class)

package com.ditchoom.tcp

import com.ditchoom.io.decode.DecodePolicy
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.Nanos
import kotlinx.coroutines.Runnable
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Validate
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test

/**
 * The real [LoopTurns] as its loop stops: the connection's thread still adds what waits, while workers already run the turns that were asked
 * for. In every order: each resumption runs once, in the order they were added, one at a time, and none is left without a turn.
 */
class LoopTurnsLincheckTest {
    private val asked = ConcurrentLinkedQueue<Runnable>()
    private val inside = AtomicInteger()
    private val together = AtomicInteger()
    private val outOfOrder = AtomicInteger()
    private val last = AtomicInteger()
    private var added = 0

    /** Every reading is later than the turn's budget: a turn runs one resumption and asks for the next turn. */
    private val clock =
        object : Clock {
            private val at = AtomicInteger()

            override fun now(): Nanos = Nanos(at.incrementAndGet() * 1_000_000_000L)

            override suspend fun sleepUntil(time: Nanos) = Unit
        }

    private val runner =
        object : TurnRunner {
            override fun ask(turns: Runnable) {
                asked.add(turns)
            }

            override fun resume(block: Runnable) = block.run()
        }

    private object Still : Clock {
        override fun now(): Nanos = Nanos(0L)

        override suspend fun sleepUntil(time: Nanos) = Unit
    }

    /** One whose turns are as long as they may be, and one whose turns are over after each resumption. */
    private val long = LoopTurns(Still, DecodePolicy.Measured, runner)
    private val short = LoopTurns(clock, DecodePolicy.Measured, runner)
    private val lastShort = AtomicInteger()

    private fun one(
        nth: Int,
        last: AtomicInteger,
        inside: AtomicInteger,
    ) = Runnable {
        if (inside.incrementAndGet() != 1) together.incrementAndGet()
        if (last.getAndSet(nth) != nth - 1) outOfOrder.incrementAndGet()
        inside.decrementAndGet()
    }

    private val insideShort = AtomicInteger()

    @Operation(nonParallelGroup = "loop")
    fun add() {
        val nth = ++added
        long.add(one(nth, last, inside))
        short.add(one(nth, lastShort, insideShort))
    }

    @Operation
    fun turn() {
        (asked.poll() ?: return).run()
    }

    @Validate
    fun eachOnceInOrder() {
        while (true) (asked.poll() ?: break).run()
        check(together.get() == 0) { "two ran at once" }
        check(outOfOrder.get() == 0) { "out of order, or twice" }
        check(last.get() == added && lastShort.get() == added) { "added $added, ran $last and $lastShort" }
    }

    @Test
    fun everyOrderOfAddsAndTurns() =
        ModelCheckingOptions()
            .threads(3)
            .actorsPerThread(3)
            .iterations(30)
            .invocationsPerIteration(1_000)
            .check(LoopTurnsLincheckTest::class.java)
}

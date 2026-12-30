package com.ditchoom.quic.quiche.core.conn

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.BufferWrapper
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.InternalBufferApi
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.quic.quiche.LincheckBudget
import org.jetbrains.lincheck.datastructures.IntGen
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Param
import org.jetbrains.lincheck.datastructures.Validate
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test

/**
 * What an ended connection holds for one stream ([HeldStream]) under two readers and the caller that lets go, in every interleaving. A reader is lent the
 * next bytes, uses some and says what it left, or takes all that is left behind bytes of its own; others look at what is owed and how much is left meanwhile.
 *
 * The audit after each: no byte seen by two reads, none out of its order for one, none lost while nobody let go, and every buffer a read was handed is
 * freed once, by it.
 */
@Param(name = "use", gen = IntGen::class, conf = "0:3")
class HeldStreamLincheckTest {
    private val handed = ConcurrentLinkedQueue<Counted>()
    private val held =
        HeldStream(
            RestedRun().also {
                it.add(piece(0, FIRST))
                it.add(piece(FIRST, ALL - FIRST))
            },
            HeldEnd.Finished,
            Handing(),
        )
    private val firstsOwn = RestedRun()
    private val secondsOwn = RestedRun()
    private val seen = Array(ALL) { AtomicInteger() }
    private val outOfOrder = AtomicInteger()
    private val letGo = AtomicInteger()

    @Operation(nonParallelGroup = "first")
    fun firstReads(
        @Param(name = "use") use: Int,
    ) = reads(use)

    @Operation(nonParallelGroup = "first")
    fun firstTakes() = takes(firstsOwn)

    @Operation(nonParallelGroup = "second")
    fun secondReads(
        @Param(name = "use") use: Int,
    ) = reads(use)

    @Operation(nonParallelGroup = "second")
    fun secondTakes() = takes(secondsOwn)

    @Operation(nonParallelGroup = "closer")
    fun free() {
        letGo.set(1)
        held.free()
    }

    @Operation(nonParallelGroup = "closer")
    fun looks() {
        held.owed()
        check(held.remaining() in 0L..ALL) { "more is left than there was" }
    }

    @Validate
    fun validate() {
        check(seen.all { it.get() <= 1 }) { "a byte was seen by two reads: ${seen.map { it.get() }}" }
        check(outOfOrder.get() == 0) { "a read was handed bytes out of order" }
        check(handed.all { it.frees.get() == 1 }) { "a copy was not freed once: ${handed.map { it.frees.get() }}" }
        if (letGo.get() == 0) check(seen.sumOf { it.get() } + held.remaining() == ALL.toLong()) { "bytes were lost" }
    }

    private fun reads(use: Int) {
        val lent = held.lend(1)
        if (lent !is HeldTake.Bytes) return
        val used = minOf(use, lent.buffer.remaining())
        sees(lent.buffer, used)
        val left = lent.buffer.remaining()
        lent.buffer.freeNativeMemory()
        held.back(left)
    }

    /** All that is left comes behind what the reader keeps, which is nothing here, and it reads it from there. */
    private fun takes(own: RestedRun) {
        held.behind(own)
        if (own.remaining == 0) return
        val taken = own.lend(own.remaining, Handing())
        sees(taken, taken.remaining())
        taken.freeNativeMemory()
        own.back(0)
    }

    private fun sees(
        buffer: PlatformBuffer,
        count: Int,
    ) {
        var before = -1
        repeat(count) {
            val byte = buffer.readByte().toInt()
            seen[byte].incrementAndGet()
            if (before >= 0 && byte != before + 1) outOfOrder.incrementAndGet()
            before = byte
        }
    }

    private fun piece(
        first: Int,
        count: Int,
    ): Rested {
        val from = BufferFactory.managed().allocate(count.bytes)
        repeat(count) { from.writeByte((first + it).toByte()) }
        return Rested.of(from, 0, count)
    }

    private inner class Handing : BufferFactory by BufferFactory.managed() {
        override fun allocate(
            size: ByteCount,
            byteOrder: ByteOrder,
        ): PlatformBuffer = Counted(BufferFactory.managed().allocate(size, byteOrder)).also { handed += it }
    }

    @OptIn(InternalBufferApi::class)
    private class Counted(
        private val inner: PlatformBuffer,
    ) : PlatformBuffer by inner,
        BufferWrapper {
        val frees = AtomicInteger()

        override fun wrapped(): PlatformBuffer = inner

        override fun freeNativeMemory() {
            frees.incrementAndGet()
        }
    }

    @Test
    fun everyByteIsOneReadsInOrderNeverLostAndEveryCopyIsFreedOnce() {
        ModelCheckingOptions()
            .sequentialSpecification(HeldStreamSpec::class.java)
            .addCustomScenario {
                parallel {
                    thread {
                        actor(HeldStreamLincheckTest::firstReads, 1)
                        actor(HeldStreamLincheckTest::firstReads, 3)
                        actor(HeldStreamLincheckTest::firstTakes)
                    }
                    thread {
                        actor(HeldStreamLincheckTest::secondReads, 2)
                        actor(HeldStreamLincheckTest::secondTakes)
                        actor(HeldStreamLincheckTest::secondReads, 1)
                    }
                    thread {
                        actor(HeldStreamLincheckTest::looks)
                        actor(HeldStreamLincheckTest::free)
                    }
                }
            }.addCustomScenario {
                parallel {
                    thread {
                        actor(HeldStreamLincheckTest::firstReads, 0)
                        actor(HeldStreamLincheckTest::firstReads, 3)
                    }
                    thread {
                        actor(HeldStreamLincheckTest::secondTakes)
                        actor(HeldStreamLincheckTest::secondReads, 2)
                    }
                    thread { actor(HeldStreamLincheckTest::looks) }
                }
            }.threads(3)
            .actorsPerThread(3)
            .iterations(LincheckBudget.scaled(60))
            .invocationsPerIteration(LincheckBudget.scaled(5_000))
            .check(this::class)
    }

    private companion object {
        const val FIRST = 3
        const val ALL = 5
    }
}

/** What every operation promises a caller: nothing but that the audit holds. */
class HeldStreamSpec {
    fun firstReads(use: Int) = Unit

    fun firstTakes() = Unit

    fun secondReads(use: Int) = Unit

    fun secondTakes() = Unit

    fun free() = Unit

    fun looks() = Unit
}

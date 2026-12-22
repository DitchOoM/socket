package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.BufferWrapper
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.InternalBufferApi
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.quic.quiche.LincheckBudget
import com.ditchoom.quic.quiche.core.conn.HeldDatagram
import com.ditchoom.quic.quiche.core.conn.HeldDatagrams
import com.ditchoom.quic.quiche.core.conn.LentAtEnd
import com.ditchoom.quic.quiche.core.conn.Rested
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Validate
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test

/**
 * The datagram memory of a connection's end, model checked as its parties use it. The datagrams held at the end
 * ([HeldDatagrams]) are taken by the one receiver, one at a time ([takeOne]) or a batch at a time ([takeBatch]), while
 * the caller's close lets go of what is left ([freeAll]). The slots a batch was lent ([LentBatch]) are read by the
 * receiver's block, which then returns ([blockReturns]), while the connection ends ([connectionEnds]): it frees the
 * ones the block took only if the block already returned, and hands on the ones it had not taken. The audit after each: every buffer is freed exactly once, and none is read after
 * it was freed.
 */
class DatagramsAtEndLincheckTest {
    /** The memory the receiver was handed held datagrams in; the receiver alone asks for it. */
    private val handed = ArrayList<Counted>()
    private val heldDatagrams = HeldDatagrams(List(HELD) { Rested.of(plain(), 0, LENGTH) }, Handing())
    private val slots = Array(LENT) { Counted() }
    private val batch = LentBatch().apply { slots.forEach { add(it, LENGTH) } }
    private val readAfterFree = AtomicInteger()

    init {
        batch.lease.lent()
    }

    @Operation(nonParallelGroup = "receiver")
    fun takeOne() {
        when (val taken = heldDatagrams.takeOne()) {
            is HeldDatagram.Taken -> read(taken.buffer).also { taken.buffer.freeNativeMemory() }
            is HeldDatagram.NoneLeft -> Unit
        }
    }

    @Operation(nonParallelGroup = "receiver")
    fun takeBatch() {
        val taken = ArrayList<PlatformBuffer>()
        heldDatagrams.takeUpTo(2) { buffer, _ -> taken += buffer }
        taken.forEach(::read)
        taken.forEach { it.freeNativeMemory() }
    }

    /** The lent batch's block reads what it was lent, then returns. */
    @Operation(nonParallelGroup = "receiver")
    fun blockReturns() {
        batch.show()
        while (batch.unread() > 0 && batch.takeNext()) read(batch.taken())
        batch.hide()
    }

    @Operation(nonParallelGroup = "closer")
    fun freeAll() = heldDatagrams.freeAll()

    /**
     * The connection ends: the slots the receiver had not taken go to the end's held datagrams (freed here as the end's
     * receives would), and the ones it took are freed unless the receiver's block still holds them.
     */
    @Operation(nonParallelGroup = "connection")
    fun connectionEnds() {
        val at = batch.lease.ended()
        slots.forEachIndexed { index, slot ->
            when {
                index >= at.taken -> slot.freeNativeMemory()
                at.holder == LentAtEnd.ConnectionFrees -> slot.freeNativeMemory()
                else -> Unit
            }
        }
    }

    @Validate
    fun validate() {
        freeAll()
        check(readAfterFree.get() == 0) { "a datagram was read after its memory was freed" }
        check(handed.all { it.frees.get() == 1 }) { "a held datagram was not freed exactly once: ${handed.map { it.frees.get() }}" }
    }

    private fun read(buffer: ReadBuffer) {
        if ((buffer as Counted).frees.get() != 0) readAfterFree.incrementAndGet()
    }

    /** Once both the block and the end ran: each lent slot was freed exactly once. */
    @Operation(nonParallelGroup = "audit")
    fun auditSlots(): Boolean = slots.all { it.frees.get() == 1 }

    @Test
    fun everyDatagramOfTheEndIsFreedOnceAndNeverReadAfterItsFree() {
        ModelCheckingOptions()
            .sequentialSpecification(DatagramsAtEndSpec::class.java)
            .addCustomScenario {
                parallel {
                    thread {
                        actor(DatagramsAtEndLincheckTest::takeOne)
                        actor(DatagramsAtEndLincheckTest::takeBatch)
                        actor(DatagramsAtEndLincheckTest::takeOne)
                    }
                    thread { actor(DatagramsAtEndLincheckTest::freeAll) }
                }
            }.addCustomScenario {
                parallel {
                    thread { actor(DatagramsAtEndLincheckTest::blockReturns) }
                    thread { actor(DatagramsAtEndLincheckTest::connectionEnds) }
                }
                post { actor(DatagramsAtEndLincheckTest::auditSlots) }
            }.addCustomScenario {
                parallel {
                    thread {
                        actor(DatagramsAtEndLincheckTest::blockReturns)
                        actor(DatagramsAtEndLincheckTest::takeBatch)
                        actor(DatagramsAtEndLincheckTest::takeBatch)
                    }
                    thread { actor(DatagramsAtEndLincheckTest::connectionEnds) }
                    thread { actor(DatagramsAtEndLincheckTest::freeAll) }
                }
                post { actor(DatagramsAtEndLincheckTest::auditSlots) }
            }.threads(3)
            .actorsPerThread(3)
            .actorsAfter(1)
            // Only the scenarios above: a generated one could free the lent slots with no block run, which no connection does.
            .iterations(0)
            .invocationsPerIteration(LincheckBudget.scaled(5_000))
            .check(this::class)
    }

    private fun plain() = BufferFactory.managed().allocate(LENGTH.bytes)

    private inner class Handing : BufferFactory by BufferFactory.managed() {
        override fun allocate(
            size: ByteCount,
            byteOrder: ByteOrder,
        ): PlatformBuffer = Counted().also { handed += it }
    }

    /** A heap buffer that counts its frees; the model checker follows only what goes through the buffer API. */
    @OptIn(InternalBufferApi::class)
    private class Counted(
        private val inner: PlatformBuffer = BufferFactory.managed().allocate(LENGTH.bytes),
    ) : PlatformBuffer by inner,
        BufferWrapper {
        override fun wrapped(): PlatformBuffer = inner

        val frees = AtomicInteger()

        override fun freeNativeMemory() {
            frees.incrementAndGet()
        }
    }

    private companion object {
        const val HELD = 4
        const val LENT = 2
        const val LENGTH = 4
    }
}

/** What every operation promises to a caller: nothing observable but that the audit holds. */
class DatagramsAtEndSpec {
    fun takeOne() = Unit

    fun takeBatch() = Unit

    fun blockReturns() = Unit

    fun freeAll() = Unit

    fun connectionEnds() = Unit

    fun auditSlots(): Boolean = true
}

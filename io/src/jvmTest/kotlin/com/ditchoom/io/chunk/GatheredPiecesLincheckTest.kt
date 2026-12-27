@file:OptIn(ExperimentalSansIoApi::class, InternalSansIoApi::class, InternalBufferApi::class)

package com.ditchoom.io.chunk

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.InternalBufferApi
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.pool.ByteSegments
import com.ditchoom.buffer.pool.isolateSegmentTable
import com.ditchoom.sansio.Backlog
import com.ditchoom.sansio.Credit
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.InternalSansIoApi
import com.ditchoom.sansio.LaneWake
import org.jetbrains.lincheck.LincheckAssertionError
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Validate
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertFailsWith

/**
 * Bytes that were gathered for a reader with many pieces, and that reader letting go of two of them on threads of its own, model checked over
 * the real [Packing], [ReceiveChunkPool] and [Credit]: with the second it has so few that it may wait for the gathered ones, and nothing else will
 * bring the lane. [Validate]: a lane that has nothing to do left nothing behind that is due.
 *
 * [LooksBeforeItTakesModel] is the control: it looks whether they are due before it takes the credit. It MUST fail.
 */
abstract class GatheredPiecesModel {
    init {
        isolateSegmentTable()
    }

    private val pool = ReceiveChunkPool(64, 4, FactoryChunkMemory(BufferFactory.managed()))

    // The flush after the offer that gathered is still to come.
    private val woken = AtomicInteger(1)
    private val wake = LaneWake { woken.incrementAndGet() }
    private val packing = Packing(pool, wake)
    internal val credit = Credit()
    internal val backlog = Backlog()
    private val busy = AtomicBoolean()
    private val pieces: List<AtomicReference<ByteSegments?>>

    init {
        val read = pool.acquire({ it }, { error("exhausted") }, { error("closed") })
        // One more than a reader may have in hand while it waits.
        pieces = List(9) { AtomicReference(read.keepUnread(it, 1, credit, wake, backlog)) }
        check(packing.gathers(1, backlog))
        check(packing.gather(read.buffer, 9, 1, backlog) == 1)
        read.release()
    }

    internal abstract fun flush()

    internal fun handUpDue() {
        if (backlog.isDue) backlog.handUp(credit).close()
    }

    @Operation
    fun readsFirst() {
        pieces[0].getAndSet(null)?.close()
    }

    @Operation
    fun readsSecond() {
        pieces[1].getAndSet(null)?.close()
    }

    @Operation(nonParallelGroup = "lane")
    fun lane() {
        if (woken.getAndSet(0) == 0) return
        busy.set(true)
        flush()
        busy.set(false)
    }

    @Validate
    fun aLaneAtRestLeftNothingDue() {
        if (woken.get() == 0 && !busy.get()) check(!backlog.isDue) { "nobody wakes the lane, and ${backlog.gathered} bytes are due" }
    }
}

class TakesThenLooksModel : GatheredPiecesModel() {
    override fun flush() {
        credit.take().let { }
        handUpDue()
    }
}

class LooksBeforeItTakesModel : GatheredPiecesModel() {
    override fun flush() {
        handUpDue()
        credit.take().let { }
    }
}

class GatheredPiecesLincheckTest {
    private fun options() =
        ModelCheckingOptions()
            .iterations(40)
            .invocationsPerIteration(3_000)
            .threads(3)
            .actorsPerThread(2)
            .actorsBefore(0)
            .actorsAfter(0)

    @Test
    fun whatIsGatheredIsHandedUpWhenItsReaderHasLittleLeft() = options().check(TakesThenLooksModel::class)

    @Test
    fun aLaneThatLooksBeforeItTakesTheCreditIsCaught() {
        val caught = assertFailsWith<LincheckAssertionError> { options().check(LooksBeforeItTakesModel::class) }
        assertContains(caught.message ?: "", "nobody wakes the lane")
    }
}

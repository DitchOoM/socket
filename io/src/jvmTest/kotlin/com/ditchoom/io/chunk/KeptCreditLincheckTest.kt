@file:OptIn(ExperimentalSansIoApi::class, InternalBufferApi::class)

package com.ditchoom.io.chunk

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.InternalBufferApi
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.pool.ByteSegments
import com.ditchoom.buffer.pool.isolateSegmentTable
import com.ditchoom.sansio.Credit
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.LaneWake
import org.jetbrains.lincheck.LincheckAssertionError
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Validate
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertFailsWith

/**
 * A kept slice released on any thread while the lane keeps again, model checked over the real [ReceiveChunk] slices
 * and [Credit]: the lane keeps a slice for flow A (one octet) or flow B (two octets), alternately, reusing a released
 * slice; any thread releases the slice out. [Validate]: each flow is credited exactly the octets of its own slices
 * released, never another flow's, and nothing released waits without a wake.
 *
 * [CreditReadAfterPushModel] is the control: a release that puts the slice back before it reads the credit and length,
 * so a lane that keeps it again in between redirects the credit. It MUST fail.
 */
abstract class KeptCreditModel {
    // Every run keeps its slices in a segment table of its own. The process-wide table's free stack, stripe cells and slot
    // generations are atomics a model checker does not rewind, so a table that outlived a run reached the next one half
    // rewound and Lincheck reported "Non-determinism found" about buffer's code, not this model's. The table has its own
    // model check in buffer (ByteSegmentsLincheckTest); here only the chunk pool's interleavings are checked.
    init {
        isolateSegmentTable()
    }

    protected val woken = AtomicBoolean()
    protected val wake = LaneWake { woken.set(true) }
    protected val creditA = Credit()
    protected val creditB = Credit()

    // The slice out and its flow, published together.
    private val out = AtomicReference<Pair<Any, Int>?>(null)
    private var nextFlow = 0
    private val expected = arrayOf(AtomicLong(), AtomicLong())
    private val taken = arrayOf(AtomicLong(), AtomicLong())

    protected abstract fun keep(
        length: Int,
        credit: Credit,
    ): Any?

    protected abstract fun release(slice: Any)

    @Operation(nonParallelGroup = LANE)
    fun keepNext() {
        if (out.get() != null) return
        val flow = nextFlow
        val slice = keep(flow + 1, if (flow == 0) creditA else creditB) ?: return
        nextFlow = 1 - flow
        out.set(slice to flow)
    }

    @Operation
    fun releaseOut() {
        val held = out.get() ?: return
        if (!out.compareAndSet(held, null)) return
        val (slice, flow) = held
        expected[flow].addAndGet((flow + 1).toLong())
        release(slice)
    }

    @Operation(nonParallelGroup = LANE)
    fun takeIfWoken() {
        if (!woken.getAndSet(false)) return
        taken[0].addAndGet(creditA.take().inWholeBytes)
        taken[1].addAndGet(creditB.take().inWholeBytes)
    }

    @Validate
    fun eachFlowCreditedItsOwnOctetsOnly() {
        // Whatever is still in the cells waits behind a wake; take it here so the totals can be compared.
        val waiting = arrayOf(creditA.take(), creditB.take())
        taken[0].addAndGet(waiting[0].inWholeBytes)
        taken[1].addAndGet(waiting[1].inWholeBytes)
        check((waiting[0] + waiting[1]) == 0.bytes || woken.get()) { "credit released with no wake to take it" }
        for (f in 0..1) check(taken[f].get() == expected[f].get()) { "flow $f credited ${taken[f].get()} of ${expected[f].get()}" }
    }
}

private const val LANE = "lane"

class RealKeptCreditModel : KeptCreditModel() {
    private val pool = ReceiveChunkPool(chunkSize = 4, capacity = 1, memory = FactoryChunkMemory(BufferFactory.managed()))
    private val chunk = pool.acquire({ it }, { error("exhausted") }, { error("closed") })

    override fun keep(
        length: Int,
        credit: Credit,
    ): Any = chunk.keep(0, length, credit, wake)

    override fun release(slice: Any) = (slice as ByteSegments).close()
}

/** The control: back on the spare list first, its credit and length read after. */
class CreditReadAfterPushModel : KeptCreditModel() {
    private class Slice {
        val open = AtomicInteger()

        @Volatile var length = 0

        @Volatile var credit: Credit = Credit()
    }

    private val slice = Slice()
    private val spare = AtomicBoolean(true)

    override fun keep(
        length: Int,
        credit: Credit,
    ): Any? {
        if (!spare.compareAndSet(true, false)) return null
        slice.length = length
        slice.credit = credit
        slice.open.set(1)
        return slice
    }

    override fun release(slice: Any) {
        val s = slice as Slice
        if (!s.open.compareAndSet(1, 0)) return
        spare.set(true)
        s.credit.released(s.length.bytes, wake)
    }
}

private fun keptOptions(): ModelCheckingOptions =
    ModelCheckingOptions()
        .threads(3)
        .actorsPerThread(3)
        .actorsBefore(1)
        .actorsAfter(2)
        .iterations(50)
        .invocationsPerIteration(1000)
        .addCustomScenario {
            initial { actor(KeptCreditModel::keepNext) }
            parallel {
                thread {
                    actor(KeptCreditModel::takeIfWoken)
                    actor(KeptCreditModel::keepNext)
                    actor(KeptCreditModel::takeIfWoken)
                }
                thread {
                    actor(KeptCreditModel::releaseOut)
                    actor(KeptCreditModel::releaseOut)
                }
            }
            post { actor(KeptCreditModel::takeIfWoken) }
        }

class KeptCreditLincheckTest {
    @Test
    fun aReleaseCreditsItsOwnFlowWhateverTheLaneKeepsMeanwhile() {
        keptOptions().check(RealKeptCreditModel::class.java)
    }
}

class CreditReadAfterPushLincheckTest {
    @Test
    fun theCreditReadAfterThePushIsCaught() {
        assertFailsWith<LincheckAssertionError> { keptOptions().check(CreditReadAfterPushModel::class.java) }
    }
}

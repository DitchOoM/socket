@file:OptIn(InternalBufferApi::class, com.ditchoom.sansio.ExperimentalSansIoApi::class, com.ditchoom.sansio.InternalSansIoApi::class)

package com.ditchoom.io.chunk

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.InternalBufferApi
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.pool.isolateSegmentTable
import com.ditchoom.io.DriverLane
import com.ditchoom.io.GrantAsk
import com.ditchoom.io.LaneSignal
import com.ditchoom.io.Rouse
import com.ditchoom.io.StarveLatch
import org.jetbrains.lincheck.LincheckAssertionError
import org.jetbrains.lincheck.datastructures.IntGen
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Param
import org.jetbrains.lincheck.datastructures.Validate
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.atomic.AtomicReferenceArray
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertFailsWith

/**
 * Readers that keep pieces past their reads against the lane that lends the next chunk, model checked over the real [ReceiveChunkPool] and
 * the lane's own latch. Two readers hold a piece each of both of the link's chunks; the lane has none, asks and parks.
 *
 * What the lane was told it may lend it gets, a lane that is parked has nothing to lend, no more chunks are kept than may be, and each is
 * counted once, whoever kept it first.
 *
 * [KeepsAndTellsNobodyModel] is the control: keeping a chunk wakes nobody. It MUST fail.
 */
@Param(name = "piece", gen = IntGen::class, conf = "0:3")
abstract class TakenOverModel {
    init {
        isolateSegmentTable()
    }

    private val signal = LaneSignal()
    private val latch = StarveLatch(signal)
    private val pool = ReceiveChunkPool(64, 2, FactoryChunkMemory(BufferFactory.managed())) { recycled(latch) }
    private val chunks = List(2) { pool.acquire({ it }, { error("exhausted") }, { error("closed") }) }

    /** Both chunks are held twice. */
    private val pieces = AtomicReferenceArray(Array<ReceiveChunk?>(4) { chunks[it / 2].also { c -> if (it % 2 == 1) c.retain() } })
    private val isKept = AtomicReferenceArray(Array(2) { false })
    private val lanes = AtomicReference<ReceiveChunk?>(null)
    private val parked = AtomicBoolean()
    private val roused = AtomicInteger()
    private val rouse = Rouse { roused.incrementAndGet() }
    private val wrong = AtomicReference("")
    private val ask = GrantAsk { if (pool.canLend()) DriverLane.Grant.Go else DriverLane.Grant.Starved }

    internal abstract fun recycled(latch: StarveLatch)

    /** The reader of [piece] keeps it past its read, or copies it and lets it go. */
    @Operation
    fun keeps(
        @Param(name = "piece") piece: Int,
    ) {
        val chunk = pieces.getAndSet(piece, null) ?: return
        if (!pool.takeOver(chunk)) return chunk.release()
        isKept.set(piece / 2, true)
        chunk.release()
    }

    @Operation
    fun reads(
        @Param(name = "piece") piece: Int,
    ) {
        pieces.getAndSet(piece, null)?.release()
    }

    @Operation(nonParallelGroup = LANE)
    fun lane() {
        if (lanes.get() != null || (parked.get() && roused.get() == 0)) return
        parked.set(false)
        roused.set(0)
        if (latch.ask(ask) == DriverLane.Grant.Go) {
            // As a read does once its bytes are there: whatever happened since, there is one.
            pool.acquire({ lanes.set(it) }, { wrong.set("a chunk was promised and there is none") }, { })
        } else if (signal.takeOrPark(rouse) == 0) {
            parked.set(true)
        }
    }

    @Validate
    fun whatIsOutIsCounted() {
        check(wrong.get() == "") { wrong.get() }
        if (parked.get() && roused.get() == 0) check(!pool.canLend()) { "lost wake-up: the lane is parked and may lend" }
        val out = (0..1).count { pieces.get(2 * it) != null || pieces.get(2 * it + 1) != null } + if (lanes.get() == null) 0 else 1
        check(pool.lentNow == out) { "${pool.lentNow} chunks are counted, $out are held" }
        check(pool.alive <= pool.slots) { "${pool.alive} chunks" }
    }

    companion object {
        const val LANE = "lane"
    }
}

class RealTakenOverModel : TakenOverModel() {
    override fun recycled(latch: StarveLatch) = latch.recycled()
}

/** The control. */
class KeepsAndTellsNobodyModel : TakenOverModel() {
    override fun recycled(latch: StarveLatch) = Unit
}

private fun options(): ModelCheckingOptions =
    ModelCheckingOptions()
        .threads(3)
        .actorsPerThread(2)
        .actorsBefore(0)
        .actorsAfter(1)
        .iterations(30)
        .invocationsPerIteration(1000)
        .addCustomScenario {
            parallel {
                thread {
                    actor(TakenOverModel::lane)
                    actor(TakenOverModel::lane)
                }
                thread { actor(TakenOverModel::keeps, 0) }
                thread { actor(TakenOverModel::keeps, 1) }
            }
        }.addCustomScenario {
            parallel {
                thread {
                    actor(TakenOverModel::lane)
                    actor(TakenOverModel::lane)
                }
                thread {
                    actor(TakenOverModel::keeps, 0)
                    actor(TakenOverModel::reads, 1)
                }
                thread { actor(TakenOverModel::keeps, 2) }
            }
        }

class TakenOverChunksLincheckTest {
    @Test
    fun aLaneHasAChunkForEachThatAReaderKeeps() {
        options().check(RealTakenOverModel::class.java)
    }

    @Test
    fun keepingWithoutAWakeIsCaught() {
        val failure = assertFailsWith<LincheckAssertionError> { options().check(KeepsAndTellsNobodyModel::class.java) }
        assertContains(failure.message.orEmpty(), "lost wake-up")
    }
}

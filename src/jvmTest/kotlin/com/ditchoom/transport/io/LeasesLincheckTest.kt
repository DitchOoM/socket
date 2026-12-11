package com.ditchoom.transport.io

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import org.jetbrains.lincheck.LincheckAssertionError
import org.jetbrains.lincheck.datastructures.IntGen
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Param
import org.jetbrains.lincheck.datastructures.Validate
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicIntegerArray
import java.util.concurrent.atomic.AtomicLongArray
import kotlin.test.Test
import kotlin.test.assertFailsWith

/**
 * [LeaseTable] model checked: threads lend and end on one stripe. [Validate]: every lease out lends its own bytes, which
 * two leases sharing a slot could not, and every ended one is over.
 *
 * [UncountedStackModel] is the control: the same stack of free slots without the count on its top. A taker that read the
 * top and stalled while that slot left, the next one left too and the first came back, takes a slot that is out. It MUST
 * fail.
 */
@Param(name = "id", gen = IntGen::class, conf = "0:3")
abstract class LeaseModel {
    @Operation
    fun lend(
        @Param(name = "id") id: Int,
    ) = lendId(id)

    @Operation
    fun end(
        @Param(name = "id") id: Int,
    ) = endId(id)

    protected abstract fun lendId(id: Int)

    protected abstract fun endId(id: Int)

    @Validate
    abstract fun everyLeaseOutIsItsOwn()
}

class LeaseTableModel : LeaseModel() {
    private val table = LeaseTable(firstSlots = 2)
    private val bytes = Array<ReadBuffer>(IDS) { BufferFactory.managed().allocate(1.bytes) }
    private val lent = AtomicLongArray(IDS)
    private val ended = AtomicLongArray(IDS)

    override fun lendId(id: Int) = lent.set(id, table.lend(bytes[id], stripe = 0))

    override fun endId(id: Int) {
        val lease = lent.getAndSet(id, 0)
        table.end(lease)
        ended.set(id, lease)
    }

    override fun everyLeaseOutIsItsOwn() {
        for (id in 0 until IDS) {
            val lease = lent.get(id)
            if (lease != 0L) check(table.bytes(lease) === bytes[id]) { "lease $id lends another's bytes" }
            val over = ended.get(id)
            if (over != 0L) check(!table.isOpen(over)) { "lease $id is open after its end" }
        }
    }
}

/** The control: slots 1 and 2, free ones stacked by index alone. */
class UncountedStackModel : LeaseModel() {
    private val top = AtomicInteger(1)
    private val below = AtomicIntegerArray(intArrayOf(0, 2, 0))
    private val slotOf = AtomicIntegerArray(IDS)

    override fun lendId(id: Int) {
        while (true) {
            val seen = top.get()
            if (seen == 0) return
            if (top.compareAndSet(seen, below.get(seen))) return slotOf.set(id, seen)
        }
    }

    override fun endId(id: Int) {
        val slot = slotOf.getAndSet(id, 0)
        if (slot == 0) return
        while (true) {
            val seen = top.get()
            below.set(slot, seen)
            if (top.compareAndSet(seen, slot)) return
        }
    }

    override fun everyLeaseOutIsItsOwn() {
        val out = (0 until IDS).map { slotOf.get(it) }.filter { it != 0 }
        check(out.distinct() == out) { "two leases out share a slot: $out" }
    }
}

private const val IDS = 4

// Only the scenarios below: a random one could end a lease that was never lent.
private fun leaseOptions(): ModelCheckingOptions =
    ModelCheckingOptions()
        .iterations(0)
        .invocationsPerIteration(20_000)
        .addCustomScenario {
            parallel {
                thread { actor(LeaseModel::lend, 0) }
                thread {
                    actor(LeaseModel::lend, 1)
                    actor(LeaseModel::lend, 2)
                    actor(LeaseModel::end, 1)
                    actor(LeaseModel::lend, 3)
                }
            }
        }

class LeasesLincheckTest {
    @Test
    fun everyLeaseOutIsItsOwn() {
        leaseOptions().check(LeaseTableModel::class.java)
    }

    @Test
    fun aStackWithNoCountLendsASlotTwice() {
        assertFailsWith<LincheckAssertionError> { leaseOptions().check(UncountedStackModel::class.java) }
    }
}

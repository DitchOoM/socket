package com.ditchoom.sansio

import org.jetbrains.lincheck.LincheckAssertionError
import org.jetbrains.lincheck.datastructures.IntGen
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Param
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicLongArray
import kotlin.test.Test
import kotlin.test.assertFailsWith

/**
 * [OrderedRing], model checked: **linearizable against the ring run sequentially**. One lane reserves, retires, and
 * retires only when woken ([RingModel.retireIfWoken], as a host does); other threads settle numbers 0..4, some never
 * reserved, some reused. A settle that leaves the lane stopped at a settled place with no wake (a lost wake-up), or a
 * stale settle that marks a reused slot, has no sequential order, so the check fails.
 *
 * [OrderedRingResetLincheckTest] adds the reset on a one-place ring: a reset decides each place once, against the
 * settles racing it, so one place is the unit that must be atomic.
 *
 * [HeadReadBeforeMarkLincheckTest] is the control: a settle that reads the head before it marks its slot. It MUST
 * fail; if it passes, this check has stopped exploring the wake-up race.
 */
@Param(name = "seq", gen = IntGen::class, conf = "0:4")
abstract class RingModel {
    protected val woken = AtomicBoolean()

    protected abstract fun reserveNext(): Long

    protected abstract fun retireRun(): String

    protected abstract fun settleSeq(
        seq: Int,
        how: Settlement,
    ): Settle

    @Operation(nonParallelGroup = LANE)
    fun reserve(): Long = reserveNext()

    @Operation(nonParallelGroup = LANE)
    fun retire(): String = retireRun()

    @Operation(nonParallelGroup = LANE)
    fun retireIfWoken(): String = if (woken.getAndSet(false)) retireRun() else ""

    // The answers are compared by their names: a value-class return would give the operation a mangled JVM name.
    @Operation
    fun done(
        @Param(name = "seq") seq: Int,
    ): String = settleSeq(seq, Settlement.Done).toString()

    @Operation
    fun abandon(
        @Param(name = "seq") seq: Int,
    ): String = settleSeq(seq, Settlement.Abandoned).toString()
}

internal const val LANE = "lane"

abstract class OrderedRingBase(
    capacity: Int,
) : RingModel() {
    protected val ring = OrderedRing(capacity, { woken.set(true) })

    override fun reserveNext(): Long = ring.reserve(0, Nanos(0), { -1L }) { it.raw }

    override fun retireRun(): String {
        val out = StringBuilder()
        ring.retire { _, how -> out.append(how.toString()[0]) }
        return out.toString()
    }

    override fun settleSeq(
        seq: Int,
        how: Settlement,
    ): Settle = ring.settle(Seq(seq.toLong()), how)
}

class OrderedRingModel : OrderedRingBase(2)

class OrderedRingResetModel : OrderedRingBase(1) {
    @Operation(nonParallelGroup = LANE)
    fun reset(): String {
        val out = StringBuilder()
        ring.reset { _, was -> out.append(was.toString()[0]) }
        return out.toString()
    }
}

/** The control: the settle reads the head first and marks its slot after, so a lane that stops in between is missed. */
class HeadReadBeforeMarkModel : RingModel() {
    private val words = AtomicLongArray(LongArray(8) { -1L })
    private val head = AtomicLong()
    private var next = 0L
    private var retired = 0L

    override fun reserveNext(): Long {
        if (next - retired == 2L) return -1L
        words.set((next and 7).toInt(), next * 4)
        return next++
    }

    override fun retireRun(): String {
        val out = StringBuilder()
        while (retired < next) {
            val state = words.get((retired and 7).toInt()) and 3
            if (state == 0L) break
            out.append(if (state == 1L) 'D' else 'A')
            retired++
            head.set(retired)
        }
        return out.toString()
    }

    override fun settleSeq(
        seq: Int,
        how: Settlement,
    ): Settle {
        val s = seq.toLong()
        val atHead = head.get() == s
        if (!words.compareAndSet((s and 7).toInt(), s * 4, s * 4 + if (how == Settlement.Done) 1 else 2)) {
            val seen = words.get((s and 7).toInt())
            return if (seen == -1L || seen ushr 2 != s) Settle.Superseded else Settle.AlreadySettled
        }
        if (atHead) woken.set(true)
        return Settle.Settled
    }
}

private fun options(): ModelCheckingOptions =
    ModelCheckingOptions()
        .threads(3)
        .actorsPerThread(3)
        .actorsBefore(2)
        .actorsAfter(2)
        .iterations(50)
        .invocationsPerIteration(1000)

private fun ringOptions(): ModelCheckingOptions =
    options().addCustomScenario {
        initial { actor(RingModel::reserve) }
        parallel {
            thread {
                actor(RingModel::reserve)
                actor(RingModel::retire)
                actor(RingModel::retireIfWoken)
            }
            thread {
                actor(RingModel::done, 0)
                actor(RingModel::done, 1)
            }
        }
        post { actor(RingModel::retireIfWoken) }
    }

private fun resetOptions(): ModelCheckingOptions =
    options().addCustomScenario {
        initial { actor(RingModel::reserve) }
        parallel {
            thread {
                actor(OrderedRingResetModel::reset)
                actor(RingModel::reserve)
                actor(RingModel::retireIfWoken)
            }
            thread { actor(RingModel::done, 0) }
            thread { actor(RingModel::abandon, 1) }
        }
        post {
            actor(RingModel::done, 1)
            actor(RingModel::retireIfWoken)
        }
    }

class OrderedRingLincheckTest {
    @Test
    fun settleAndRetireHaveOneOrder() {
        ringOptions().check(OrderedRingModel::class.java)
    }
}

class OrderedRingResetLincheckTest {
    @Test
    fun aResetDecidesEachPlaceOnceAgainstItsSettles() {
        resetOptions().check(OrderedRingResetModel::class.java)
    }
}

class HeadReadBeforeMarkLincheckTest {
    @Test
    fun theHeadReadBeforeMarkSettleIsCaught() {
        assertFailsWith<LincheckAssertionError> { ringOptions().check(HeadReadBeforeMarkModel::class.java) }
    }
}

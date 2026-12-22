package com.ditchoom.sansio

import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import org.jetbrains.lincheck.LincheckAssertionError
import org.jetbrains.lincheck.datastructures.IntGen
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Param
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLongArray
import kotlin.test.Test
import kotlin.test.assertFailsWith

/**
 * The session's in-flight table, model checked: **linearizable against the table run sequentially**. Callers on any
 * thread reserve, submit and abandon places for two ops; the lane drains (only when woken, as a pump does), settles and
 * sweeps. Every op callback runs on the lane, so each lane answer carries what the ops have seen (`r`un, `m`ilestone, `s`ettled,
 * `e`nded): a place decided twice (an abandoned op settled anyway, an op ended and also handed a place, an op run twice
 * or never) has no sequential order and fails.
 *
 * [CheckThenFreeLincheckTest] is the control: a settle that reads the abandoned bit and then frees the place with a
 * plain store. It MUST fail; if it passes, this check has stopped exploring the abandon/settle race.
 */
@Param(name = "op", gen = IntGen::class, conf = "0:1")
abstract class TableModel {
    protected val woken = AtomicBoolean()
    protected val seqs = AtomicLongArray(longArrayOf(-1, -1))
    protected val seen = Array(2) { StringBuffer() }

    protected inner class Seen(
        private val id: Int,
    ) : Op() {
        override fun save(into: CallBuilder) = Unit

        override fun run(now: Nanos) {
            seen[id].append('r')
        }

        override fun settled(outcome: OpResult) {
            seen[id].append('s')
        }

        override fun ended(end: Failure) {
            seen[id].append('e')
        }

        override fun reached(milestone: OpResult) {
            seen[id].append('m')
        }
    }

    protected val ops = arrayOf(Seen(0), Seen(1))

    protected abstract fun reserveOp(id: Int): String

    protected abstract fun submitOp(id: Int): String

    protected abstract fun abandonOp(id: Int): String

    protected abstract fun drainQueue()

    protected abstract fun settleOp(id: Int): String

    protected abstract fun sweepAll()

    protected open fun reachOp(id: Int): String = throw UnsupportedOperationException()

    @Operation
    fun reserve(
        @Param(name = "op") id: Int,
    ): String = reserveOp(id)

    @Operation
    fun submit(
        @Param(name = "op") id: Int,
    ): String = submitOp(id)

    @Operation
    fun abandon(
        @Param(name = "op") id: Int,
    ): String = abandonOp(id)

    /**
     * The lane's turn inside the parallel part: drains if woken, answers nothing. A submit is two steps (queue the place,
     * then store its inbox entry and wake), so a turn between them may or may not run it; what every op saw is checked
     * by [drainIfWoken] once the threads are done, which a lost wake-up or a double run still fails.
     */
    @Operation(nonParallelGroup = LANE)
    fun pump(): String {
        if (woken.getAndSet(false)) drainQueue()
        return ""
    }

    @Operation(nonParallelGroup = LANE)
    fun drainIfWoken(): String {
        if (woken.getAndSet(false)) drainQueue()
        return "${seen[0]}|${seen[1]}"
    }

    @Operation(nonParallelGroup = LANE)
    fun settle(
        @Param(name = "op") id: Int,
    ): String = settleOp(id) + seen[id]

    /** A milestone for the op's place, on the lane; answers what the op has seen so far. */
    @Operation(nonParallelGroup = LANE)
    fun reach(
        @Param(name = "op") id: Int,
    ): String = reachOp(id) + seen[id]

    @Operation(nonParallelGroup = LANE)
    fun sweep(): String {
        sweepAll()
        return "${seen[0]}|${seen[1]}"
    }
}

open class InFlightTableModel(
    places: Int,
) : TableModel() {
    constructor() : this(2)

    private val table = InFlightTable(places, Interleave.None)
    private val wake = LaneWake { woken.set(true) }

    override fun reserveOp(id: Int): String {
        val seq = table.reserve(ops[id])
        if (seq >= 0) seqs.set(id, seq)
        return when (seq) {
            InFlightTable.FULL -> "full "
            InFlightTable.ENDED -> "ended "
            else -> "reserved "
        }
    }

    override fun submitOp(id: Int): String = table.submit(seqs.get(id), wake).toString() + " "

    override fun abandonOp(id: Int): String = table.abandon(seqs.get(id)).toString() + " "

    override fun drainQueue() = table.drain(Nanos(0))

    override fun settleOp(id: Int): String {
        val seq = seqs.get(id)
        // The machine settles only what ran: a place still reserved or queued is skipped, as a protocol would.
        return try {
            table.settle(seq, OpResult(0)).toString() + " "
        } catch (e: PlaceNotRun) {
            "notRun "
        }
    }

    override fun sweepAll() = table.sweep(End.WeFinished, Nanos(0))

    override fun reachOp(id: Int): String =
        try {
            table.reach(seqs.get(id), OpResult(1)).toString() + " "
        } catch (e: PlaceNotRun) {
            "notRun "
        }
}

/** One place: a reserve on another thread gets it only once the lane has settled or a caller abandoned the holder. */
class OnePlaceModel : InFlightTableModel(1)

/** The control: settle checks the abandoned bit, then frees with a plain store, so an abandon in between is lost. */
class CheckThenFreeModel : TableModel() {
    private val words = AtomicLongArray(2) // per op: 0 free, 1 ran, 2 ran + abandoned

    override fun reserveOp(id: Int): String {
        words.set(id, 1)
        ops[id].run(Nanos(0))
        return "reserved "
    }

    override fun submitOp(id: Int): String = "Submit.Queued "

    override fun abandonOp(id: Int): String = if (words.compareAndSet(id, 1, 2)) "Settled " else "AlreadySettled "

    override fun drainQueue() = Unit

    override fun settleOp(id: Int): String {
        val w = words.get(id)
        if (w == 0L) return "AlreadySettled "
        words.set(id, 0)
        if (w == 1L) ops[id].settled(OpResult(0))
        return "Settled "
    }

    override fun sweepAll() = Unit
}

/**
 * The control for milestones: a reach that tells the op and then writes the place's word back with a plain store (to
 * record the milestone, say), so an abandon in between is lost and the settle that follows calls the abandoned op.
 */
class StoreBackModel : TableModel() {
    private val words = AtomicLongArray(2) // per op: 0 free, 1 ran, 2 ran + abandoned

    override fun reserveOp(id: Int): String {
        words.set(id, 1)
        ops[id].run(Nanos(0))
        return "reserved "
    }

    override fun submitOp(id: Int): String = "Submit.Queued "

    override fun abandonOp(id: Int): String = if (words.compareAndSet(id, 1, 2)) "Settled " else "AlreadySettled "

    override fun drainQueue() = Unit

    override fun settleOp(id: Int): String {
        val w = words.getAndSet(id, 0)
        if (w == 0L) return "AlreadySettled "
        if (w == 1L) ops[id].settled(OpResult(0))
        return "Settled "
    }

    override fun sweepAll() = Unit

    override fun reachOp(id: Int): String {
        val w = words.get(id)
        if (w == 0L) return "AlreadySettled "
        if (w == 1L) ops[id].reached(OpResult(1))
        words.set(id, w)
        return "Settled "
    }
}

// Only the scenarios below: a generated one may reserve one op twice at once, which no protocol client does and which
// makes the model's own number bookkeeping (read, then use) the race under test.
private fun options(): ModelCheckingOptions =
    ModelCheckingOptions()
        .iterations(0)
        .invocationsPerIteration(5000)

private fun abandonSettleOptions(): ModelCheckingOptions =
    options().addCustomScenario {
        initial {
            actor(TableModel::reserve, 0)
            actor(TableModel::submit, 0)
            actor(TableModel::drainIfWoken)
        }
        parallel {
            thread { actor(TableModel::settle, 0) }
            thread { actor(TableModel::abandon, 0) }
        }
        post { actor(TableModel::settle, 0) }
    }

// Submit queues its place, then stores the inbox entry and wakes. An abandon that sees the place queued in that gap
// cannot be ordered against a lane turn that missed the entry, so the races with the end keep the two apart: op 0 was
// submitted before and is abandoned against the end; op 1 is reserved and submitted against it.
private fun endOptions(): ModelCheckingOptions =
    options().addCustomScenario {
        initial {
            actor(TableModel::reserve, 0)
            actor(TableModel::submit, 0)
        }
        parallel {
            thread {
                actor(TableModel::pump)
                actor(TableModel::sweep)
            }
            thread { actor(TableModel::abandon, 0) }
            thread {
                actor(TableModel::reserve, 1)
                actor(TableModel::submit, 1)
            }
        }
        post {
            actor(TableModel::drainIfWoken)
            actor(TableModel::settle, 1)
        }
    }

private fun onePlaceOptions(): ModelCheckingOptions =
    options().addCustomScenario {
        initial {
            actor(TableModel::reserve, 0)
            actor(TableModel::submit, 0)
            actor(TableModel::drainIfWoken)
        }
        parallel {
            thread {
                actor(TableModel::settle, 0)
                actor(TableModel::pump)
            }
            thread {
                actor(TableModel::reserve, 1)
                actor(TableModel::submit, 1)
            }
            thread { actor(TableModel::abandon, 1) }
        }
        post {
            actor(TableModel::drainIfWoken)
            actor(TableModel::settle, 1)
        }
    }

// A milestone told on the lane while the caller abandons, then another once both are done: the op is told the first
// only if the milestone came before the abandon, and never the second.
private fun reachAbandonOptions(): ModelCheckingOptions =
    options().addCustomScenario {
        initial {
            actor(TableModel::reserve, 0)
            actor(TableModel::submit, 0)
            actor(TableModel::drainIfWoken)
        }
        parallel {
            thread { actor(TableModel::reach, 0) }
            thread { actor(TableModel::abandon, 0) }
        }
        post {
            actor(TableModel::reach, 0)
            actor(TableModel::settle, 0)
        }
    }

class InFlightLincheckTest {
    @Test
    fun aMilestoneAndAnAbandonDecideWhetherTheOpIsToldOnce() {
        reachAbandonOptions().check(InFlightTableModel::class.java)
    }

    @Test
    fun abandonAndSettleDecideAPlaceOnce() {
        abandonSettleOptions().check(InFlightTableModel::class.java)
    }

    @Test
    fun submitAbandonAndTheEndDecideEachPlaceOnce() {
        endOptions().check(InFlightTableModel::class.java)
    }

    @Test
    fun aPlaceFreedOnTheLaneIsTakenFromAnotherThreadOnce() {
        onePlaceOptions().check(OnePlaceModel::class.java)
    }
}

class StoreBackLincheckTest {
    @Test
    fun aMilestoneThatLosesARacingAbandonIsCaught() {
        assertFailsWith<LincheckAssertionError> { reachAbandonOptions().check(StoreBackModel::class.java) }
    }
}

class CheckThenFreeLincheckTest {
    @Test
    fun theCheckThenFreeSettleIsCaught() {
        assertFailsWith<LincheckAssertionError> { abandonSettleOptions().check(CheckThenFreeModel::class.java) }
    }
}

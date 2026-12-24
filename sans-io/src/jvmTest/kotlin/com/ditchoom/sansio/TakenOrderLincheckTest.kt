package com.ditchoom.sansio

import com.ditchoom.outcome.Failure
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Validate
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.Test
import kotlin.test.assertFails

/**
 * The order in which a recording says the machine took calls, model checked with the real table: callers on two threads place and submit,
 * one gives its call up again, and the lane runs what is queued. Whatever the order, the places a turn tells are those that ran, in the
 * order they ran.
 */
open class TakenOrderModel {
    private val table = InFlightTable(8, Interleave.None)
    private val woken = AtomicBoolean()
    private val wake = LaneWake { woken.set(true) }
    private val kept = TakesKept(ReplayLane.Off).also { table.takes = it }

    /** The places in the order the machine was asked. */
    private val ran = ArrayList<Long>()

    /** The places in the order the recording has them. */
    protected val told = ArrayList<Long>()

    /** The places in the order their callers noted them, each before it submitted. */
    protected val noted = CopyOnWriteArrayList<Long>()

    private inner class Call : Op() {
        var seq = -1L

        override fun run(now: Nanos) {
            ran += seq
        }

        override fun settled(outcome: OpResult) = Unit

        override fun ended(end: Failure) = Unit

        override fun save(into: CallBuilder) = Unit
    }

    private fun begin(): Long {
        val call = Call()
        val seq = table.reserve(call)
        check(seq >= 0) { "the table has room: $seq" }
        call.seq = seq
        noted.add(seq)
        table.submit(seq, wake).let { }
        return seq
    }

    @Operation
    fun call() {
        begin()
    }

    @Operation
    fun callAndGiveUp() {
        val seq = begin()
        table.cancelQueued(seq, wake).let { }
    }

    @Operation(nonParallelGroup = "lane")
    fun turn() {
        table.drain(Nanos(0))
        val taken = kept.taken()
        for (i in 0 until taken.size) if (taken.fate(i) == Fate.Ran) told += taken.place(i).raw
    }

    protected open fun recorded(): List<Long> = told

    @Validate
    fun theRecordingHasTheOrderOfTheMachine() {
        turn()
        check(
            recorded().filter {
                it in ran
            } == ran &&
                ran.all { it in recorded() },
        ) { "swapped: the machine took $ran, the recording says ${recorded()}" }
    }
}

/** The control: the recording is what the callers noted. Two that submit at once must be seen swapped. */
class NotedOrderControl : TakenOrderModel() {
    override fun recorded(): List<Long> = noted
}

class TakenOrderLincheckTest {
    private fun options(): ModelCheckingOptions =
        ModelCheckingOptions()
            .threads(2)
            .actorsPerThread(2)
            .actorsBefore(0)
            .actorsAfter(0)
            .iterations(30)
            .invocationsPerIteration(2_000)

    @Test
    fun aRecordingHasTheCallsInTheOrderTheMachineTookThem() {
        options().check(TakenOrderModel::class.java)
    }

    @Test
    fun theModelSeesTwoCallsSwappedWhenTheirCallersNoteThem() {
        val failure = assertFails { options().check(NotedOrderControl::class.java) }
        check("swapped" in failure.toString()) { "it failed, but not on the order: $failure" }
    }
}

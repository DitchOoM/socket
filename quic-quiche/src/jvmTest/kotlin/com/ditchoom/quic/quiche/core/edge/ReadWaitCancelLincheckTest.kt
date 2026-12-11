@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.quic.quiche.LincheckBudget
import org.jetbrains.lincheck.LincheckAssertionError
import org.jetbrains.lincheck.datastructures.IntGen
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Param
import org.jetbrains.lincheck.datastructures.Validate
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.test.Test
import kotlin.test.assertFailsWith

/**
 * The real [ReadHoldCell] ([HoldModel]) under every interleaving of a read that parks (the stream's reader), the loop
 * that answers it, ends the connection or runs the stream's block back, and the cancellation of the reader's job. The
 * audit after each: every read that parked has its caller resumed exactly once if the hold left it and never if it still
 * holds it, its watch let go as often as it was resumed, and a cancellation resumes a caller cancelled only while it
 * won the read off the hold.
 */
@Param(name = "count", gen = IntGen::class, conf = "1:4")
abstract class ReadWaitCancelModel(
    private val control: Control,
) {
    /** What the model is made to get wrong, to show it sees it; [None] is the real code. */
    enum class Control { None, CancelsWithoutTheHold, DropsBytesLentToACancelledCaller }

    private val hold = HoldModel()
    private val parked = ArrayList<HoldModel.ParkedRead>()
    private val latest = AtomicReference<HoldModel.ParkedRead?>(null)
    private val jobCancelled = AtomicInt(0)
    private val filled = AtomicInt(0)

    @Operation(nonParallelGroup = "reader")
    fun parks(
        @Param(name = "count") need: Int,
    ) {
        val read = hold.parks(need)
        if (!read.published) return
        parked.add(read)
        latest.store(read)
    }

    @Operation(nonParallelGroup = "reader")
    fun blockReturns() = hold.blockReturns(4)

    /** The caller that was lent bytes takes them: its block runs, or its job was cancelled and it throws without running it. */
    @Operation(nonParallelGroup = "reader")
    fun callerTakes() {
        when {
            jobCancelled.load() == 0 -> hold.blockReturns(4)
            control == Control.DropsBytesLentToACancelledCaller -> hold.dropsTheLentBytes()
            else -> hold.cancelledAfterLend()
        }
    }

    @Operation(nonParallelGroup = "loop")
    fun holds(
        @Param(name = "count") count: Int,
    ) {
        // The bytes are counted from the first fill: a second one would start the count again.
        if (filled.compareAndSet(0, 1)) hold.holds(count)
    }

    @Operation(nonParallelGroup = "loop")
    fun answers() {
        hold.answersWaiting()
    }

    @Operation(nonParallelGroup = "loop")
    fun end() = hold.end()

    @Operation(nonParallelGroup = "canceller")
    fun cancels() {
        val read = latest.load() ?: return
        jobCancelled.store(1)
        if (control == Control.CancelsWithoutTheHold) read.waiting.answered(ReadNext.Cancelled) else hold.cancelledAt(read.waiting.epoch)
    }

    @Validate
    fun validate() {
        for (read in parked) {
            val resumed = read.caller.resumed.load()
            val holdsIt = hold.now() === read.waiting
            check(resumed == if (holdsIt) 0 else 1) { "a read the hold ${if (holdsIt) "still has" else "left"} was resumed $resumed times" }
            check(read.caller.let.load() == resumed) { "the watch was let go ${read.caller.let.load()} times for $resumed resumes" }
            check(read.caller.cancelled.load() <= 1) { "a read was resumed cancelled more than once" }
        }
        // Every lent byte is consumed by exactly one block or is still the stream's: none twice, none lost, none left with a caller that threw.
        check(!hold.sawAByteTwice()) { "a byte was seen by two blocks" }
        check(!hold.lost()) { "a byte was lost" }
        val lent = hold.now().let { it is ReadHold.Lent || it is ReadHold.LentLast || it is ReadHold.EndedLent }
        check(!lent || hold.blockOut()) { "bytes lent to a caller that threw were never given back" }
    }

    protected fun options(): ModelCheckingOptions =
        ModelCheckingOptions()
            .sequentialSpecification(ReadWaitCancelSpec::class.java)
            .addCustomScenario {
                initial { actor(ReadWaitCancelModel::holds, 3) }
                parallel {
                    thread {
                        actor(ReadWaitCancelModel::parks, 2)
                        actor(ReadWaitCancelModel::callerTakes)
                    }
                    thread { actor(ReadWaitCancelModel::answers) }
                    thread { actor(ReadWaitCancelModel::cancels) }
                }
            }.addCustomScenario {
                initial { actor(ReadWaitCancelModel::holds, 3) }
                parallel {
                    thread {
                        actor(ReadWaitCancelModel::parks, 2)
                        actor(ReadWaitCancelModel::callerTakes)
                        actor(ReadWaitCancelModel::parks, 2)
                    }
                    thread {
                        actor(ReadWaitCancelModel::answers)
                        actor(ReadWaitCancelModel::end)
                    }
                    thread {
                        actor(ReadWaitCancelModel::cancels)
                        actor(ReadWaitCancelModel::cancels)
                    }
                }
            }.threads(3)
            .actorsPerThread(3)
            .actorsBefore(1)
            .actorsAfter(0)
            .iterations(LincheckBudget.scaled(100))
            .invocationsPerIteration(LincheckBudget.scaled(5_000))
}

class ReadWaitCancelSpec {
    fun parks(need: Int) = Unit

    fun blockReturns() = Unit

    fun callerTakes() = Unit

    fun holds(count: Int) = Unit

    fun answers() = Unit

    fun end() = Unit

    fun cancels() = Unit
}

@Param(name = "count", gen = IntGen::class, conf = "1:4")
class ReadWaitCancelLincheckTest : ReadWaitCancelModel(Control.None) {
    @Test
    fun aParkedReadsCallerIsResumedOnceWhicheverOfTheAnswerAndTheCancellationComesFirst() {
        options().check(this::class)
    }
}

/** The control: a cancellation that resumes without winning the read off the hold resumes it twice when an answer came first. The model must catch it. */
@Param(name = "count", gen = IntGen::class, conf = "1:4")
class ReadWaitCancelWithoutTheHoldLincheckTest : ReadWaitCancelModel(Control.CancelsWithoutTheHold) {
    @Test
    fun theModelCatchesACancellationThatDoesNotTakeTheReadOffTheHold() {
        assertFailsWith<LincheckAssertionError> { options().check(this::class) }
    }
}

/** The control: a cancelled caller that drops the bytes it was lent leaves the hold lent to a block that never runs. The model must catch it. */
@Param(name = "count", gen = IntGen::class, conf = "1:4")
class ReadWaitCancelDropsLentBytesLincheckTest : ReadWaitCancelModel(Control.DropsBytesLentToACancelledCaller) {
    @Test
    fun theModelCatchesACancelledCallerThatDoesNotGiveBackTheBytesItWasLent() {
        assertFailsWith<LincheckAssertionError> { options().check(this::class) }
    }
}

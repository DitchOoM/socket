@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.quic.quiche.LincheckBudget
import org.jetbrains.lincheck.LincheckAssertionError
import org.jetbrains.lincheck.datastructures.IntGen
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Param
import org.jetbrains.lincheck.datastructures.Validate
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
    private val cancelsWithoutTheHold: Boolean,
) {
    private val hold = HoldModel()
    private val parked = ArrayList<HoldModel.ParkedRead>()
    private val latest = AtomicReference<HoldModel.ParkedRead?>(null)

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

    @Operation(nonParallelGroup = "loop")
    fun holds(
        @Param(name = "count") count: Int,
    ) = hold.holds(count)

    @Operation(nonParallelGroup = "loop")
    fun answers() {
        hold.answersWaiting()
    }

    @Operation(nonParallelGroup = "loop")
    fun end() = hold.end()

    @Operation(nonParallelGroup = "canceller")
    fun cancels() {
        val read = latest.load() ?: return
        if (cancelsWithoutTheHold) read.waiting.answered(ReadNext.Cancelled) else hold.cancelledAt(read.waiting.epoch)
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
    }

    protected fun options(): ModelCheckingOptions =
        ModelCheckingOptions()
            .sequentialSpecification(ReadWaitCancelSpec::class.java)
            .addCustomScenario {
                initial { actor(ReadWaitCancelModel::holds, 3) }
                parallel {
                    thread { actor(ReadWaitCancelModel::parks, 2) }
                    thread { actor(ReadWaitCancelModel::answers) }
                    thread { actor(ReadWaitCancelModel::cancels) }
                }
            }.addCustomScenario {
                initial { actor(ReadWaitCancelModel::holds, 3) }
                parallel {
                    thread {
                        actor(ReadWaitCancelModel::parks, 2)
                        actor(ReadWaitCancelModel::blockReturns)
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

    fun holds(count: Int) = Unit

    fun answers() = Unit

    fun end() = Unit

    fun cancels() = Unit
}

@Param(name = "count", gen = IntGen::class, conf = "1:4")
class ReadWaitCancelLincheckTest : ReadWaitCancelModel(cancelsWithoutTheHold = false) {
    @Test
    fun aParkedReadsCallerIsResumedOnceWhicheverOfTheAnswerAndTheCancellationComesFirst() {
        options().check(this::class)
    }
}

/** The control: a cancellation that resumes without winning the read off the hold resumes it twice when an answer came first. The model must catch it. */
@Param(name = "count", gen = IntGen::class, conf = "1:4")
class ReadWaitCancelWithoutTheHoldLincheckTest : ReadWaitCancelModel(cancelsWithoutTheHold = true) {
    @Test
    fun theModelCatchesACancellationThatDoesNotTakeTheReadOffTheHold() {
        assertFailsWith<LincheckAssertionError> { options().check(this::class) }
    }
}

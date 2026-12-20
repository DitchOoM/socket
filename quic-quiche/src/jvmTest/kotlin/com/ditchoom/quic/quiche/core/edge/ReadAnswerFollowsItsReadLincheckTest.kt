@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.quic.quiche.LincheckBudget
import org.jetbrains.lincheck.LincheckAssertionError
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Validate
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.test.Test
import kotlin.test.assertFailsWith

/**
 * The real [ReadHoldCell] ([HoldModel]) under every interleaving of the loop's pass over a parked read after the stream's
 * end ([HoldModel.drains]), the cancellation of that read's job, and the next read the caller parks. The stream keeps
 * [KEPT] bytes; the first read needs one more, the next needs one. The audit: the short end is only ever the answer of a
 * read that needs more than is kept, every read is resumed once if the hold left it and never if it still has it, and no
 * byte is lost.
 */
abstract class ReadAnswerFollowsItsReadModel(
    /** The control: the loop answers whichever read waits when it answers, not the one it looked at. */
    private val looksAgain: Boolean,
) {
    private val hold = HoldModel().also { it.holds(KEPT) }
    private val first = AtomicReference<HoldModel.ParkedRead?>(null)
    private val parked = ArrayList<HoldModel.ParkedRead>()

    @Operation(nonParallelGroup = "reader")
    fun parksForMore() {
        val read = hold.parks(KEPT + 1)
        if (!read.published) return
        parked.add(read)
        first.store(read)
    }

    @Operation(nonParallelGroup = "reader")
    fun parksForOne() {
        val read = hold.parks(1)
        if (read.published) parked.add(read)
    }

    @Operation(nonParallelGroup = "loop")
    fun drains() {
        hold.drains(looksAgain)
    }

    @Operation(nonParallelGroup = "canceller")
    fun cancelsTheFirst() {
        val read = first.load() ?: return
        hold.cancelledAt(read.waiting.epoch)
    }

    @Validate
    fun validate() {
        for (read in parked) {
            val resumed = read.caller.resumed.load()
            val holdsIt = hold.now() === read.waiting
            check(resumed == if (holdsIt) 0 else 1) { "a read the hold ${if (holdsIt) "still has" else "left"} was resumed $resumed times" }
            check(read.caller.short.load() == 0 || read.waiting.want.need > KEPT) {
                "a read that needs ${read.waiting.want.need} of the $KEPT kept bytes was answered the stream's end short of it"
            }
        }
        check(!hold.lost()) { "a byte was lost" }
    }

    protected fun options(): ModelCheckingOptions =
        ModelCheckingOptions()
            .sequentialSpecification(ReadAnswerFollowsItsReadSpec::class.java)
            .addCustomScenario {
                parallel {
                    thread {
                        actor(ReadAnswerFollowsItsReadModel::parksForMore)
                        actor(ReadAnswerFollowsItsReadModel::parksForOne)
                    }
                    thread { actor(ReadAnswerFollowsItsReadModel::drains) }
                    thread { actor(ReadAnswerFollowsItsReadModel::cancelsTheFirst) }
                }
            }.threads(3)
            .actorsPerThread(2)
            .actorsBefore(0)
            .actorsAfter(0)
            .iterations(LincheckBudget.scaled(20))
            .invocationsPerIteration(LincheckBudget.scaled(5_000))

    private companion object {
        const val KEPT = 3
    }
}

class ReadAnswerFollowsItsReadSpec {
    fun parksForMore() = Unit

    fun parksForOne() = Unit

    fun drains() = Unit

    fun cancelsTheFirst() = Unit
}

class ReadAnswerFollowsItsReadLincheckTest : ReadAnswerFollowsItsReadModel(looksAgain = false) {
    @Test
    fun theLoopsShortAnswerReachesOnlyTheReadItWasDecidedFor() {
        options().check(this::class)
    }
}

/** The control: the answer given to whichever read waits reaches a read parked after the cancelled one. The model must catch it. */
class ReadAnswerToWhoeverWaitsLincheckTest : ReadAnswerFollowsItsReadModel(looksAgain = true) {
    @Test
    fun theModelCatchesAShortAnswerThatReachesAReadItWasNotDecidedFor() {
        assertFailsWith<LincheckAssertionError> { options().check(this::class) }
    }
}

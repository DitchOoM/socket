@file:OptIn(InternalSansIoApi::class)

package com.ditchoom.sansio

import com.ditchoom.outcome.End
import org.jetbrains.lincheck.LincheckAssertionError
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Validate
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertFailsWith

/**
 * The callback of a transfer that moves and ends on its loop, set by another thread, over the real [TransferMeter]. The one set before throws.
 * In every order the answer holds: Live is called for the end once, TooLate never, and what the callback threw is no other's.
 *
 * [WipesWhatStandsModel] is the control: a loop that takes off whatever stands there after a callback threw. It must fail.
 */
abstract class TransferMeterModel {
    protected val ends = AtomicInteger()
    private val answer = AtomicReference<Subscribed>(Subscribed.TooLate(End.WeFinished))

    protected abstract fun throwing()

    protected abstract fun subscribe(): Subscribed

    protected abstract fun pass()

    protected abstract fun last()

    @Operation(runOnce = true)
    fun oneThatThrowsIsSet() = throwing()

    @Operation(nonParallelGroup = "loop", runOnce = true)
    fun itMoves() = pass()

    @Operation(nonParallelGroup = "loop", runOnce = true)
    fun itEnds() = last()

    @Operation(runOnce = true)
    fun anotherIsSet() = answer.set(subscribe())

    @Validate
    fun theAnswerHolds() {
        val due = if (answer.get() === Subscribed.Live) 1 else 0
        check(ends.get() == due) { "answered ${answer.get()}, called ${ends.get()} times for the end" }
    }
}

class RealTransferMeterModel : TransferMeterModel() {
    private val board = TransferBoard()
    private val meter: TransferMeter = board.meter()

    override fun throwing() {
        meter.progress.onChange { throw IllegalStateException("the app's") }.let { }
    }

    override fun subscribe(): Subscribed = meter.progress.onChange { if (it.state is TransferState.Over) ends.incrementAndGet() }

    override fun pass() {
        meter.sent(1)
        board.endPass()
    }

    override fun last() {
        meter.over(End.WeFinished)
        board.endPass()
    }
}

class WipesWhatStandsModel : TransferMeterModel() {
    private val change = AtomicInteger(NONE)

    override fun throwing() = change.set(THROWS)

    override fun subscribe(): Subscribed {
        change.set(COUNTS)
        return Subscribed.Live
    }

    override fun pass() {
        if (change.get() == THROWS) change.set(NONE)
    }

    override fun last() {
        // The end claims it, and a subscriber that came after it would be told so.
        if (change.getAndSet(NONE) == COUNTS) ends.incrementAndGet()
    }

    private companion object {
        const val NONE = 0
        const val THROWS = 1
        const val COUNTS = 2
    }
}

private fun options(ends: Boolean) =
    ModelCheckingOptions()
        .iterations(0)
        .invocationsPerIteration(4_000)
        .addCustomScenario {
            initial { actor(TransferMeterModel::oneThatThrowsIsSet) }
            parallel {
                thread {
                    actor(TransferMeterModel::itMoves)
                    if (ends) actor(TransferMeterModel::itEnds)
                }
                thread { actor(TransferMeterModel::anotherIsSet) }
            }
            if (!ends) post { actor(TransferMeterModel::itEnds) }
        }

class TransferMeterLincheckTest {
    @Test
    fun whatACallbackIsAnsweredHoldsWhateverTheOneBeforeItDid() = options(ends = true).check(RealTransferMeterModel::class.java)

    @Test
    fun aCallbackSetAsTheOneBeforeItThrowsIsStillCalled() = options(ends = false).check(RealTransferMeterModel::class.java)
}

class WipesWhatStandsLincheckTest {
    @Test
    fun aLoopThatTakesOffWhateverStandsThereIsCaught() {
        val found = assertFailsWith<LincheckAssertionError> { options(ends = false).check(WipesWhatStandsModel::class.java) }
        assertContains(found.stackTraceToString(), "called 0 times")
    }
}

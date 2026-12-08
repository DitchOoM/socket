package com.ditchoom.socket.quic.core.edge

import com.ditchoom.socket.quic.LincheckBudget
import org.jetbrains.lincheck.LincheckAssertionError
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Validate
import kotlin.test.Test
import kotlin.test.assertFailsWith

/** What a model's loop does with the total on the side: nothing, or gives back what a connection held a second time. */
enum class TotalLeaks { None, GivesTwice }

/**
 * Two connections' budgets that share one total too small for both, under every interleaving of their senders, which
 * ask for room and queue it, and their loops, which drain, shrink and end. The real [SendBudget] and [SendTotal]. After
 * both ended, every byte of the total is back, exactly once; and a connection never holds more than its limit above the floor.
 */
abstract class SendTotalModel(
    private val leaks: TotalLeaks = TotalLeaks.None,
) {
    private val total = SendTotal(CAPACITY)
    private val a = SendBudget(SendLimits.Default, SEND_RESERVE, total)
    private val b = SendBudget(SendLimits.Default, SEND_RESERVE, total)

    @Operation(nonParallelGroup = "a")
    fun queueA() = queue(a)

    @Operation(nonParallelGroup = "b")
    fun queueB() = queue(b)

    private fun queue(budget: SendBudget) {
        val room = budget.room(0)
        if (room > 0) budget.queued(minOf(room, BYTES))
    }

    @Operation(nonParallelGroup = "a")
    fun drainA() = drain(a)

    @Operation(nonParallelGroup = "b")
    fun drainB() = drain(b)

    private fun drain(budget: SendBudget) {
        val held = budget.claimed()
        budget.gone(budget.used())
        budget.drained(Drain.KeptUp, pressed = true)
        if (leaks == TotalLeaks.GivesTwice) total.give(held)
    }

    @Operation(nonParallelGroup = "a")
    fun stuckA() = a.drained(Drain.Stuck, pressed = true)

    @Operation(runOnce = true)
    fun endA() = a.close()

    @Validate
    fun validate() {
        a.close()
        b.close()
        check(total.free() == CAPACITY) { "the total has ${total.free()} of its $CAPACITY once both ended" }
        check(a.claimed() == 0 && b.claimed() == 0) { "an ended connection holds ${a.claimed()} and ${b.claimed()}" }
    }

    protected fun options(): ModelCheckingOptions =
        ModelCheckingOptions()
            .sequentialSpecification(SendTotalSpec::class.java)
            .threads(2)
            .actorsPerThread(3)
            .actorsBefore(0)
            .actorsAfter(0)
            .iterations(LincheckBudget.scaled(30))
            .invocationsPerIteration(LincheckBudget.scaled(2_000))

    private companion object {
        /** Less than two connections' limits above their floors, so they meet the end of it. */
        const val CAPACITY = 100_000L
        const val BYTES = 40_000
    }
}

class SendTotalLincheckTest : SendTotalModel() {
    @Test
    fun everyByteOfTheTotalIsBackOnceBothConnectionsEnded() = options().check(this::class)
}

/** The control: a loop that gives back what the connection held a second time. The model must catch it. */
class SendTotalGivesTwiceLincheckTest : SendTotalModel(TotalLeaks.GivesTwice) {
    @Test
    fun theModelCatchesBytesGivenBackTwice() {
        assertFailsWith<LincheckAssertionError> { options().check(this::class) }
    }
}

class SendTotalSpec {
    fun queueA() = Unit

    fun queueB() = Unit

    fun drainA() = Unit

    fun drainB() = Unit

    fun stuckA() = Unit

    fun endA() = Unit
}

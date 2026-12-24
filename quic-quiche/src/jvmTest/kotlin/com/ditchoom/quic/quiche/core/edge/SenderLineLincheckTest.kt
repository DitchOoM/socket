package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.io.Deadline
import com.ditchoom.quic.quiche.LincheckBudget
import com.ditchoom.quic.quiche.core.testing.HandClock
import org.jetbrains.lincheck.LincheckAssertionError
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import kotlin.test.Test
import kotlin.test.assertFailsWith

/**
 * Calls that wait for a stream's one sender: each gets its turn, alone, and none waits for a release that already came.
 * A call that stays suspended has no place in the specification, whose sends all return.
 */
abstract class SenderLineModel(
    private val takesItsTurn: Boolean,
) {
    private val gate = SenderGate(HandClock().clocks())
    private var sending = 0

    @Operation
    suspend fun sendOne(): Int = send()

    @Operation
    suspend fun sendTwo(): Int = send()

    /** One call as it waits, then holds the sender: what it saw of any other, 0. */
    private suspend fun send(): Int {
        if (takesItsTurn) gate.awaitTurn(Deadline.UntilClosed)
        val others = sending
        sending = 1
        sending = 0
        if (takesItsTurn) gate.release()
        return others
    }

    protected fun options(): ModelCheckingOptions =
        ModelCheckingOptions()
            .sequentialSpecification(SenderLineSpec::class.java)
            .threads(2)
            .actorsPerThread(2)
            .actorsBefore(0)
            .actorsAfter(0)
            .iterations(LincheckBudget.scaled(20))
            .invocationsPerIteration(LincheckBudget.scaled(3_000))
}

class SenderLineSpec {
    suspend fun sendOne(): Int = 0

    suspend fun sendTwo(): Int = 0
}

class SenderLineLincheckTest : SenderLineModel(takesItsTurn = true) {
    @Test
    fun everyCallGetsItsTurnAlone() {
        options().check(this::class)
    }
}

/** The control: calls that send without their turn. The model must catch it. */
class SenderLineBypassedLincheckTest : SenderLineModel(takesItsTurn = false) {
    @Test
    fun theModelCatchesTwoSendersAtOnce() {
        assertFailsWith<LincheckAssertionError> { options().check(this::class) }
    }
}

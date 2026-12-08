package com.ditchoom.socket.quic.core.edge

import com.ditchoom.socket.quic.LincheckBudget
import org.jetbrains.lincheck.LincheckAssertionError
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Validate
import kotlin.test.Test
import kotlin.test.assertFailsWith

/**
 * Calls that wait for a stream's one sender: each gets its turn, alone, and none waits for a release that already came.
 * A call that stays suspended has no place in the specification, whose sends all return.
 */
abstract class SenderLineModel(
    looksAgain: Boolean,
) {
    private val gate = SenderGate()
    private val turn: SenderTurn =
        if (looksAgain) {
            gate
        } else {
            object : SenderTurn {
                override fun claim() = gate.claim()

                override fun isFree() = false
            }
        }
    private var sending = 0

    @Operation
    suspend fun sendOne(): Int = send()

    @Operation
    suspend fun sendTwo(): Int = send()

    /** One call as it waits, then holds the sender: what it saw of any other, 0. */
    private suspend fun send(): Int {
        if (gate.claimInLine() == SenderClaim.Busy) gate.waits().turn(turn)
        val others = sending
        sending = 1
        sending = 0
        gate.release()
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

class SenderLineLincheckTest : SenderLineModel(looksAgain = true) {
    @Test
    fun everyCallGetsItsTurnAlone() {
        options().check(this::class)
    }
}

/** The control: a call that parks without looking again at the sender misses its release. The model must catch it. */
class SenderLineMissedReleaseLincheckTest : SenderLineModel(looksAgain = false) {
    @Test
    fun theModelCatchesAMissedRelease() {
        assertFailsWith<LincheckAssertionError> { options().check(this::class) }
    }
}

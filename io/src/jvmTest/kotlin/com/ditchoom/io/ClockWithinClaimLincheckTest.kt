package com.ditchoom.io

import org.jetbrains.lincheck.LincheckAssertionError
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Validate
import kotlin.test.Test
import kotlin.test.assertFailsWith

/**
 * The claim `Clock.within` puts on a call: the answer and the budget's ring are two threads, and the first to take the claim
 * decides. The audit, once both have run: the answer was told it won exactly when the claim reads answered, so a ring that
 * came second never turned an answered call elapsed, and a ring that came first never lost to an answer.
 */
internal open class ClaimModel {
    protected open val claim = Claim()
    private var answerWon = false
    private var answered = false

    @Operation
    fun answer() {
        answerWon = claim.answered()
        answered = true
    }

    @Operation
    fun ring() = claim.wake()

    @Validate
    fun validate() {
        if (!answered) return
        val state = claim.state.load()
        check(answerWon == (state == ANSWERED)) { "the answer was told $answerWon, the claim reads $state" }
    }
}

/** The claim without its compare-and-set: the answer stores whatever it finds, as a plain write would. */
internal class BlindClaimModel : ClaimModel() {
    override val claim =
        object : Claim() {
            override fun answeredBy(): Boolean {
                val open = state.load() == OPEN
                state.store(ANSWERED)
                return open
            }
        }
}

private fun claimOptions(): ModelCheckingOptions =
    ModelCheckingOptions()
        .iterations(0)
        .invocationsPerIteration(5000)
        .addCustomScenario {
            parallel {
                thread { actor(ClaimModel::answer) }
                thread { actor(ClaimModel::ring) }
            }
        }

class ClockWithinClaimLincheckTest {
    @Test
    fun theFirstToTakeTheClaimDecides() {
        claimOptions().check(ClaimModel::class.java)
    }

    @Test
    fun aClaimTakenWithAPlainWriteLetsBothWin() {
        assertFailsWith<LincheckAssertionError> { claimOptions().check(BlindClaimModel::class.java) }
    }
}

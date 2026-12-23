package com.ditchoom.io

import com.ditchoom.testshared.AllocationWindows
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * The shared allocation gate's own proof: a charge that lands in one window (a JIT compile request's) is not held against the code, and
 * an allocation the code makes every time it runs is.
 */
class AllocationWindowsTest {
    @Volatile
    private var sink: Any? = null

    @Test
    fun aChargeInOneWindowIsNotTheCodes() {
        var window = 0
        val smallest =
            AllocationWindows.smallestOf {
                if (window++ == 3) sink = ByteArray(4096)
            }
        assertEquals(0L, smallest, "one window of eight allocated; the code allocates nothing")
    }

    @Test
    fun anAllocationInEveryWindowIsCaught() {
        val smallest = AllocationWindows.smallestOf { sink = ByteArray(1024) }
        assertTrue(smallest >= 1024, "the planted array is in every window: $smallest")
    }

    @Test
    fun aWindowThatHeldPassesAndAllWindowsOverFail() {
        AllocationWindows.holdsInSmallestOf { window -> if (window < 7) throw AssertionError("allocated in window $window") }
        assertFailsWith<AssertionError> {
            AllocationWindows.holdsInSmallestOf { window -> throw AssertionError("allocated in window $window") }
        }
    }

    // ---- one test pair for each function that hands a gate its number: a one-time charge forced into round 1 moves nothing, one
    // extra object per operation (the mutant) is in every round and turns the number red. ---------------------------------------------

    private val me = Thread.currentThread().id

    /** The work of one round: [OPS] operations, each one extra object when [mutant]; the one-time charge when [charge]. */
    private fun ops(
        mutant: Boolean,
        charge: Boolean,
    ) {
        if (charge) sink = ByteArray(ONE_TIME)
        repeat(OPS) { if (mutant) sink = ByteArray(OBJECT) }
    }

    private fun assertCured(smallest: Long) = assertEquals(0L, smallest, "a one-time charge in round 1 is no cost per operation")

    private fun assertCaught(smallest: Long) =
        assertTrue(smallest >= OPS * OBJECT, "one extra object per operation is in every round: $smallest")

    @Test
    fun smallestOfIgnoresARoundOneChargeAndCatchesAnObjectPerOperation() {
        var round = 0
        assertCured(AllocationWindows.smallestOf { ops(mutant = false, charge = round++ == 0) })
        assertCaught(AllocationWindows.smallestOf { ops(mutant = true, charge = false) })
    }

    @Test
    fun smallestOnIgnoresARoundOneChargeAndCatchesAnObjectPerOperation() {
        var round = 0
        assertCured(AllocationWindows.smallestOn(me) { ops(mutant = false, charge = round++ == 0) })
        assertCaught(AllocationWindows.smallestOn(me) { ops(mutant = true, charge = false) })
    }

    @Test
    fun roundsOnIgnoresARoundOneChargeAndCatchesAnObjectPerOperation() {
        var round = 0
        assertCured(AllocationWindows.roundsOn(longArrayOf(me)) { ops(mutant = false, charge = round++ == 0) }.smallest(0))
        assertCaught(AllocationWindows.roundsOn(longArrayOf(me)) { ops(mutant = true, charge = false) }.smallest(0))
    }

    @Test
    fun phasesOnIgnoresARoundOneChargeAndCatchesAnObjectPerOperation() {
        var round = 0
        val cured =
            AllocationWindows.phasesOn(me, AllocationWindows.WINDOWS, 1) { it.measure(0) { ops(mutant = false, charge = round++ == 0) } }
        assertCured(cured.smallest(0))
        assertCaught(
            AllocationWindows
                .phasesOn(me, AllocationWindows.WINDOWS, 1) {
                    it.measure(0) { ops(mutant = true, charge = false) }
                }.smallest(0),
        )
    }

    @Test
    fun aRoundOfASettledRunnerIgnoresARoundOneChargeAndCatchesAnObjectPerOperation() {
        var round = 0
        val cured =
            List(AllocationWindows.WINDOWS) { AllocationWindows.roundOn { it.measure { ops(mutant = false, charge = round++ == 0) } } }
        assertCured(AllocationWindows.smallest(cured))
        val caught = List(AllocationWindows.WINDOWS) { AllocationWindows.roundOn { it.measure { ops(mutant = true, charge = false) } } }
        assertCaught(AllocationWindows.smallest(caught))
    }

    @Test
    fun aTallyIgnoresARoundOneChargeAndCatchesAnObjectPerOperation() {
        val cured = AllocationWindows.Tally()
        repeat(AllocationWindows.WINDOWS) { round -> cured.window { ops(mutant = false, charge = round == 0) } }
        assertCured(cured.smallest)
        val caught = AllocationWindows.Tally()
        repeat(AllocationWindows.WINDOWS) { caught.window { ops(mutant = true, charge = false) } }
        assertCaught(caught.smallest)
    }

    /** An object every second round is in no smallest round; the median holds it, and still ignores a charge in one round. */
    @Test
    fun theMedianCatchesWhatHalfOfTheRoundsAllocateAndIgnoresARoundOneCharge() {
        var round = 0
        val rare = AllocationWindows.roundsOn(longArrayOf(me)) { ops(mutant = round++ % 2 == 1, charge = false) }
        assertCured(rare.smallest(0))
        assertCaught(rare.median(0))
        round = 0
        assertCured(AllocationWindows.roundsOn(longArrayOf(me)) { ops(mutant = false, charge = round++ == 0) }.median(0))
        round = 0
        val phases =
            AllocationWindows.phasesOn(me, AllocationWindows.WINDOWS, 1) {
                it.measure(0) { ops(mutant = round++ % 2 == 1, charge = false) }
            }
        assertCured(phases.smallest(0))
        assertCaught(phases.median(0))
        round = 0
        assertCured(
            AllocationWindows
                .phasesOn(me, AllocationWindows.WINDOWS, 1) { it.measure(0) { ops(mutant = false, charge = round++ == 0) } }
                .median(0),
        )
    }

    /** One round of eight that allocates is in neither the smallest nor the middle one: the total holds it. */
    @Test
    fun theTotalCatchesWhatOneRoundOfEightAllocates() {
        var round = 0
        val rounds = AllocationWindows.roundsOn(longArrayOf(me)) { ops(mutant = round++ == 5, charge = false) }
        assertCured(rounds.smallest(0))
        assertCured(rounds.median(0))
        assertCaught(rounds.total(0))
        round = 0
        val phases =
            AllocationWindows.phasesOn(me, AllocationWindows.WINDOWS, 1) { it.measure(0) { ops(mutant = round++ == 5, charge = false) } }
        assertCured(phases.smallest(0))
        assertCured(phases.median(0))
        assertCaught(phases.total(0))
    }

    @Test
    fun oneWindowIsNotAGate() {
        assertFailsWith<IllegalArgumentException> { AllocationWindows.smallestOf(1) { } }
        assertFailsWith<IllegalArgumentException> { AllocationWindows.roundsOn(longArrayOf(me), 1) { } }
    }

    private companion object {
        const val OPS = 100
        const val OBJECT = 64
        const val ONE_TIME = 45_000
    }
}

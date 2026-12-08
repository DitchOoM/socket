package com.ditchoom.sansio.call

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.seconds

/**
 * The budget's roll, with a racing call forced at each named point (run from the pause, on the roller's own stack):
 * the racing call must neither be lost nor counted twice, and the roller's own operation must land exactly once.
 */
class BudgetInterleavingTest {
    private val second = 1.seconds.inWholeNanoseconds

    /** A budget whose pause runs [racer] once at [point]. */
    private fun racing(
        point: Int,
        percent: Int,
        racer: (BudgetCounter) -> Unit,
    ): BudgetCounter {
        lateinit var counter: BudgetCounter
        var fired = false
        counter =
            BudgetCounter(
                RetryBudget.Default
                    .withPercent(percent)
                    .withMinimum(0)
                    .withWindow(10.seconds),
            ) { at ->
                if (at == point && !fired) {
                    fired = true
                    racer(counter)
                }
            }
        return counter
    }

    @Test
    fun aDepositRacingAClaimedRollHelpsItAndIsCountedOnceAfterIt() {
        // 9 calls at second 0; a deposit at second 0 races the roll a withdraw at second 1 claimed: it completes the
        // roll (the withdraw is decided on the 9 sealed calls) and then counts in the new bucket.
        val c = racing(BudgetCounter.Pause.ROLL_CLAIMED, 10) { it.deposit(0) }
        repeat(9) { c.deposit(0) }
        assertEquals(false, c.withdraw(1 * second), "decided on 9 calls: 10 % allows none")
        assertEquals(true, c.withdraw(1 * second), "the racing deposit counted: 10 calls allow 1")
        assertEquals(false, c.withdraw(1 * second), "and only 1")
    }

    @Test
    fun aDepositRacingASealedRollLandsInTheNewBucketNotLost() {
        val c = racing(BudgetCounter.Pause.SEALED, 10) { it.deposit(0) }
        repeat(9) { c.deposit(0) }
        assertEquals(false, c.withdraw(1 * second), "9 calls sealed before the race: 10 % of 9 allows none")
        assertEquals(true, c.withdraw(1 * second), "the racing deposit was counted after the roll: 10 calls allow 1")
        assertEquals(false, c.withdraw(1 * second))
    }

    @Test
    fun aWithdrawRacingARollIsDecidedOnceAndTheRollersOwnOnce() {
        // 20 calls allow 2 at 10 %: the racer and the roller each take one; a third is refused.
        val c = racing(BudgetCounter.Pause.ROLL_CLAIMED, 10) { assertEquals(true, it.withdraw(0)) }
        repeat(20) { c.deposit(0) }
        assertEquals(true, c.withdraw(1 * second))
        assertEquals(false, c.withdraw(1 * second))
    }

    @Test
    fun twoRollsRacingInstallOneWindowAndBothOperationsCount() {
        val c = racing(BudgetCounter.Pause.ROLL_CLAIMED, 10) { it.deposit(2 * second) }
        repeat(9) { c.deposit(0) }
        c.deposit(1 * second)
        assertEquals(true, c.withdraw(1 * second), "11 calls in the window allow 1")
        assertEquals(false, c.withdraw(2 * second))
    }
}

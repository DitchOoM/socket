package com.ditchoom.sansio.call

import org.jetbrains.lincheck.LincheckAssertionError
import org.jetbrains.lincheck.datastructures.IntGen
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Param
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.time.Duration.Companion.seconds

/**
 * The retry budget, model checked: calls and retries from any thread at times across three buckets of the window are
 * **linearizable against the same budget run sequentially**. A lost count (a racing deposit dropped by a roll), a count
 * taken twice, or a withdraw decided on a stale window has no sequential order and fails.
 *
 * [OverwritingRollLincheckTest] is the control: a roll that rebuilds the window from a read of the current word and
 * installs it with a plain set, so a call racing the roll is lost. It MUST fail.
 */
@Param(name = "t", gen = IntGen::class, conf = "0:2")
abstract class BudgetModel {
    protected abstract fun depositAt(t: Int)

    protected abstract fun withdrawAt(t: Int): Boolean

    @Operation
    fun deposit(
        @Param(name = "t") t: Int,
    ) = depositAt(t)

    @Operation
    fun withdraw(
        @Param(name = "t") t: Int,
    ): Boolean = withdrawAt(t)

    protected companion object {
        val budget =
            RetryBudget.Default
                .withPercent(50)
                .withMinimum(0)
                .withWindow(20.seconds)
        val bucket = 2.seconds.inWholeNanoseconds
    }
}

class BudgetCounterModel : BudgetModel() {
    private val counter = BudgetCounter(budget)

    override fun depositAt(t: Int) = counter.deposit(t * bucket)

    override fun withdrawAt(t: Int): Boolean = counter.withdraw(t * bucket)
}

/** Control: per-bucket counts in an immutable snapshot, replaced by read-modify-set. Lost updates under races only. */
class OverwritingRollModel : BudgetModel() {
    private class Snap(
        val epoch: Int,
        val calls: Int,
        val retries: Int,
    )

    private val snap = AtomicReference(Snap(0, 0, 0))

    override fun depositAt(t: Int) {
        val s = snap.get()
        snap.set(if (t > s.epoch) Snap(t, s.calls + 1, s.retries) else Snap(s.epoch, s.calls + 1, s.retries))
    }

    override fun withdrawAt(t: Int): Boolean {
        val s = snap.get()
        if (s.retries + 1 > s.calls / 2) return false
        snap.set(Snap(maxOf(t, s.epoch), s.calls, s.retries + 1))
        return true
    }
}

private fun options() =
    ModelCheckingOptions()
        .iterations(60)
        .invocationsPerIteration(2_000)
        .threads(2)
        .actorsPerThread(3)
        .actorsBefore(2)
        .actorsAfter(1)

class BudgetLincheckTest {
    @Test
    fun theBudgetIsLinearizable() = options().check(BudgetCounterModel::class.java)
}

class OverwritingRollLincheckTest {
    @Test
    fun theControlLosesACountAndIsCaught() {
        assertFailsWith<LincheckAssertionError> { options().check(OverwritingRollModel::class.java) }
    }
}

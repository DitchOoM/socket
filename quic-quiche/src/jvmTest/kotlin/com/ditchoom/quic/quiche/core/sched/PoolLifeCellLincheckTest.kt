package com.ditchoom.quic.quiche.core.sched

import com.ditchoom.quic.quiche.LincheckBudget
import org.jetbrains.lincheck.LincheckAssertionError
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import kotlin.test.Test
import kotlin.test.assertFailsWith

private fun options(): ModelCheckingOptions =
    ModelCheckingOptions()
        .threads(3)
        .actorsPerThread(2)
        .actorsBefore(1)
        .actorsAfter(1)
        .iterations(LincheckBudget.scaled(30))
        .invocationsPerIteration(LincheckBudget.scaled(2_000))

/** [PoolLifeCell] is linearizable: exactly one caller is told the pool ended, and no use enters after. */
class PoolLifeCellLincheckTest {
    private val cell = PoolLifeCell()

    @Operation
    fun enter(): String = cell.enter().name

    @Operation
    fun leave(): String = cell.leave().name

    @Operation
    fun stop(): String = cell.stop().name

    @Operation
    fun end(): String = cell.end().name

    @Test
    fun everyInterleavingIsOneAfterAnother() = options().check(this::class)
}

/** The control: an ending that looks and then ends, in two steps. The model must catch two callers told they ended it. */
class PoolEndedInTwoStepsLincheckTest {
    private val cell = PoolLifeCell()

    @Operation
    fun enter(): String = cell.enter().name

    @Operation
    fun end(): String =
        if (cell.load() is PoolLife.Stopped) {
            PoolEnding.NotByThis.name
        } else {
            cell.end()
            PoolEnding.Ended.name
        }

    @Test
    fun theModelCatchesAnEndingInTwoSteps() {
        assertFailsWith<LincheckAssertionError> { options().check(this::class) }
    }
}

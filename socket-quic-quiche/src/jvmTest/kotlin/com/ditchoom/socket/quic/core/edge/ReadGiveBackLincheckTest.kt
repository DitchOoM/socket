package com.ditchoom.socket.quic.core.edge

import com.ditchoom.socket.quic.LincheckBudget
import org.jetbrains.lincheck.LincheckAssertionError
import org.jetbrains.lincheck.datastructures.IntGen
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Param
import org.jetbrains.lincheck.datastructures.Validate
import kotlin.test.Test
import kotlin.test.assertFailsWith

/** [GiveBackModel] under every interleaving of the loop, the stream's reader and the caller's stop. */
@Param(name = "count", gen = IntGen::class, conf = "0:2")
abstract class ReadGiveBackModelCheck internal constructor(
    sweeping: Sweeps,
) {
    private val model = GiveBackModel(sweeping)

    @Operation(nonParallelGroup = "loop")
    fun loopReads(
        @Param(name = "count") count: Int,
    ) = model.loopReads(count)

    @Operation(nonParallelGroup = "loop")
    fun streamEnds() = model.streamEnds()

    @Operation(nonParallelGroup = "loop")
    fun end() = model.end()

    @Operation(nonParallelGroup = "loop")
    fun runs() = model.runs()

    @Operation(nonParallelGroup = "loop")
    fun sweeps() = model.sweeps()

    @Operation(nonParallelGroup = "reader")
    fun blockReturns(
        @Param(name = "count") take: Int,
    ) = model.blockReturns(take)

    @Operation(nonParallelGroup = "stopper")
    fun stop() = model.stop()

    @Validate
    fun validate() = model.wrong().let { check(it.isEmpty()) { it } }

    protected fun options(): ModelCheckingOptions =
        ModelCheckingOptions()
            .sequentialSpecification(ReadGiveBackSpec::class.java)
            .threads(3)
            .actorsPerThread(3)
            .actorsBefore(1)
            .actorsAfter(0)
            .iterations(LincheckBudget.scaled(60))
            .invocationsPerIteration(LincheckBudget.scaled(3_000))
}

class ReadGiveBackLincheckTest : ReadGiveBackModelCheck(Sweeps.WhileNobodyHasIt) {
    @Test
    fun aBufferGoesBackOnceNobodyUsesItAfterAndNoneIsOutWithNothingToReadAfterTwoSweeps() = options().check(this::class)
}

/** The control: a sweep that takes the buffer back while a block has it. The model must catch it. */
class ReadGiveBackTooLateLincheckTest : ReadGiveBackModelCheck(Sweeps.WhoeverHasIt) {
    @Test
    fun theModelCatchesASweepThatTakesABufferABlockHas() {
        assertFailsWith<LincheckAssertionError> { options().check(this::class) }
    }
}

class ReadGiveBackSpec {
    fun loopReads(count: Int) = Unit

    fun streamEnds() = Unit

    fun end() = Unit

    fun runs() = Unit

    fun sweeps() = Unit

    fun blockReturns(take: Int) = Unit

    fun stop() = Unit
}

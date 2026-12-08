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
    givesBack: GivesBack,
) {
    private val model = GiveBackModel(givesBack)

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

class ReadGiveBackLincheckTest : ReadGiveBackModelCheck(GivesBack.WhileItHasIt) {
    @Test
    fun aBufferGoesBackOnceNobodyUsesItAfterAndNoneIsOutWithNothingToRead() = options().check(this::class)
}

/** The control: a block that gives the buffer back after it returned the stream to the loop. The model must catch it. */
class ReadGiveBackTooLateLincheckTest : ReadGiveBackModelCheck(GivesBack.AfterItReturned) {
    @Test
    fun theModelCatchesAGiveBackOfABufferTheLoopHasAgain() {
        assertFailsWith<LincheckAssertionError> { options().check(this::class) }
    }
}

class ReadGiveBackSpec {
    fun loopReads(count: Int) = Unit

    fun streamEnds() = Unit

    fun end() = Unit

    fun runs() = Unit

    fun blockReturns(take: Int) = Unit

    fun stop() = Unit
}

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

/** [InboxModel] under every interleaving of the loop and the stream's handler lane. */
@Param(name = "count", gen = IntGen::class, conf = "0:2")
abstract class InboxGiveBackModelCheck internal constructor(
    looks: ReceiverLooks = ReceiverLooks.InItsCall,
    takes: Int = InboxModel.ALL,
) {
    private val model = InboxModel(looks, takes)

    @Operation(nonParallelGroup = "loop")
    fun bytes(
        @Param(name = "count") count: Int,
    ) = model.bytes(count)

    @Operation(nonParallelGroup = "loop")
    fun end() = model.end()

    @Operation(nonParallelGroup = "loop")
    fun late() = model.late()

    @Operation(nonParallelGroup = "loop")
    fun sweeps() = model.sweeps()

    @Operation(nonParallelGroup = "lane")
    fun lane() = model.lane()

    @Validate
    fun validate() = model.wrong().let { check(it.isEmpty()) { it } }

    protected fun options(): ModelCheckingOptions =
        ModelCheckingOptions()
            .sequentialSpecification(InboxGiveBackSpec::class.java)
            .threads(2)
            .actorsPerThread(3)
            .actorsBefore(1)
            .actorsAfter(0)
            .iterations(LincheckBudget.scaled(40))
            .invocationsPerIteration(LincheckBudget.scaled(2_000))
}

class InboxGiveBackLincheckTest : InboxGiveBackModelCheck() {
    @Test
    fun aBufferGoesBackOnceNobodyUsesItAfterAndTheEndIsToldOnce() = options().check(this::class)
}

class InboxGiveBackStalledLincheckTest : InboxGiveBackModelCheck(takes = 1) {
    @Test
    fun aReceiverThatLeavesBytesLosesNoBufferAndHearsTheEndOnce() = options().check(this::class)
}

/** The control: a receiver that uses the bytes of a call after it returned. The model must see the buffer is gone. */
class InboxUsedLateLincheckTest : InboxGiveBackModelCheck(ReceiverLooks.AtTheLastCallsBytes) {
    @Test
    fun theModelCatchesABufferUsedAfterItWentBack() {
        assertFailsWith<LincheckAssertionError> { options().check(this::class) }
    }
}

class InboxGiveBackSpec {
    fun bytes(count: Int) = Unit

    fun end() = Unit

    fun late() = Unit

    fun sweeps() = Unit

    fun lane() = Unit
}

@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.quic.quiche.LincheckBudget
import org.jetbrains.lincheck.LincheckAssertionError
import org.jetbrains.lincheck.datastructures.IntGen
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Param
import org.jetbrains.lincheck.datastructures.Validate
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.test.Test
import kotlin.test.assertFailsWith

/**
 * The real [ReadHoldCell] ([HoldModel]) under every interleaving of the loop (holds bytes, lends them to a block, ends
 * the connection, frees a let-go buffer), the stream's one reader (a read after the end, a lent block's return) and
 * the caller's stop, which meets the end on its own thread once the connection refuses work. A lent block may grow the buffer before it returns. The audit after each: no byte seen twice or
 * after the buffer went back, the end never answered while bytes it did not show were kept, no kept byte lost, the
 * buffer given back at most once and only the one a block last grew into, never grown once given back, and the stream
 * unread at the end exactly while its buffer keeps bytes.
 */
@Param(name = "count", gen = IntGen::class, conf = "1:4")
abstract class ReadHoldCellModel(
    forgetsLast: Boolean,
) {
    private val hold = HoldModel(forgetsLast)

    @Operation(nonParallelGroup = "loop")
    fun holds(
        @Param(name = "count") count: Int,
    ) = hold.holds(count)

    @Operation(nonParallelGroup = "loop")
    fun lendsToBlock() = hold.lendsToBlock()

    @Operation(nonParallelGroup = "loop")
    fun lendsLastToBlock() = hold.lendsLastToBlock()

    @Operation(nonParallelGroup = "loop")
    fun end() = hold.end()

    @Operation(nonParallelGroup = "loop")
    fun runs() = hold.runs()

    @Operation(nonParallelGroup = "reader")
    fun read(
        @Param(name = "count") need: Int,
    ) {
        hold.read(need)
    }

    @Operation(nonParallelGroup = "reader")
    fun blockReturns(
        @Param(name = "count") take: Int,
    ) = hold.blockReturns(take)

    @Operation(nonParallelGroup = "reader")
    fun blockGrowsAndReturns(
        @Param(name = "count") take: Int,
    ) = hold.blockGrowsAndReturns(take)

    /** Reads and a receiver are the app's one after the other: it is refused while a block has the bytes, and takes what a read left. */
    @Operation(nonParallelGroup = "reader")
    fun receiverComes() = hold.receiverComes()

    @Operation(nonParallelGroup = "stopper")
    fun stop() = hold.stop()

    /** The job of a read that waits for the ended connection's bytes to rest is cancelled. */
    @Operation(nonParallelGroup = "stopper")
    fun cancelsRead() = hold.cancelledAt(HoldModel.REST_WAIT)

    @Validate
    fun validate() {
        check(hold.seenTwice.load() == 0) { "a kept byte was seen by two reads" }
        check(hold.seenAfterFree.load() == 0) { "a kept byte was seen after the buffer went back" }
        check(hold.poolBacks.load() <= 1) { "the pool's buffer went back twice" }
        check(hold.readAfterPoolBack.load() == 0) { "the bytes were read where the pool's buffer had been" }
        check(hold.busyForNothing.load() == 0) { "a read was told another one is under way, and none was" }
        check(!hold.leftWaiting()) { "a read that waited for the bytes to rest was never answered" }
        check(hold.endBeforeBytes.load() == 0) { "a read was answered the end while bytes it was not shown were kept" }
        check(hold.freed.load() <= 1) { "the buffer went back twice" }
        check(hold.grewAfterFree.load() == 0) { "a block grew a buffer that had gone back" }
        check(!hold.gaveBackStale()) { "the buffer given back was not the one a block last grew into" }
        check(!hold.lost()) { "kept bytes were lost" }
        check(!hold.neverFreed()) { "a last read returned and the loop ran, yet the buffer that keeps nothing was never given back" }
        check(!hold.unreadWrong()) { "the stream's place among the unread ones disagrees with what its buffer keeps" }
    }

    protected fun options(): ModelCheckingOptions =
        ModelCheckingOptions()
            .sequentialSpecification(ReadHoldCellSpec::class.java)
            // The orders the end's publish and notice race with: a read after the end, a lent block's return, a stop.
            .addCustomScenario {
                initial { actor(ReadHoldCellModel::holds, 2) }
                parallel {
                    thread { actor(ReadHoldCellModel::end) }
                    thread {
                        actor(ReadHoldCellModel::read, 1)
                        actor(ReadHoldCellModel::read, 1)
                    }
                    thread { actor(ReadHoldCellModel::stop) }
                }
                post { actor(ReadHoldCellModel::runs) }
            }.addCustomScenario {
                initial {
                    actor(ReadHoldCellModel::holds, 3)
                    actor(ReadHoldCellModel::lendsToBlock)
                }
                parallel {
                    thread { actor(ReadHoldCellModel::end) }
                    thread {
                        actor(ReadHoldCellModel::blockReturns, 1)
                        actor(ReadHoldCellModel::read, 2)
                    }
                }
            }.addCustomScenario {
                initial { actor(ReadHoldCellModel::holds, 2) }
                parallel {
                    thread { actor(ReadHoldCellModel::end) }
                    thread { actor(ReadHoldCellModel::read, 2) }
                }
            }.addCustomScenario {
                // A read that comes while the bytes are put to rest is cancelled, and another follows it.
                initial { actor(ReadHoldCellModel::holds, 2) }
                parallel {
                    thread { actor(ReadHoldCellModel::end) }
                    thread {
                        actor(ReadHoldCellModel::read, 1)
                        actor(ReadHoldCellModel::read, 2)
                    }
                    thread {
                        actor(ReadHoldCellModel::cancelsRead)
                        actor(ReadHoldCellModel::stop)
                    }
                }
                post { actor(ReadHoldCellModel::runs) }
            }.addCustomScenario {
                // A receive's block grows the buffer while the connection ends and the caller stops the stream.
                initial {
                    actor(ReadHoldCellModel::holds, 3)
                    actor(ReadHoldCellModel::lendsToBlock)
                }
                parallel {
                    thread {
                        actor(ReadHoldCellModel::end)
                        actor(ReadHoldCellModel::runs)
                    }
                    thread {
                        actor(ReadHoldCellModel::blockGrowsAndReturns, 1)
                        actor(ReadHoldCellModel::read, 1)
                    }
                    thread { actor(ReadHoldCellModel::stop) }
                }
            }.addCustomScenario {
                // A stream per request: the last read's return, whatever it kept, and the loop's pass after it.
                initial {
                    actor(ReadHoldCellModel::holds, 3)
                    actor(ReadHoldCellModel::lendsLastToBlock)
                }
                parallel {
                    thread { actor(ReadHoldCellModel::blockReturns, 3) }
                    thread { actor(ReadHoldCellModel::runs) }
                }
                post { actor(ReadHoldCellModel::runs) }
            }.addCustomScenario {
                initial {
                    actor(ReadHoldCellModel::holds, 3)
                    actor(ReadHoldCellModel::lendsLastToBlock)
                }
                parallel {
                    thread { actor(ReadHoldCellModel::blockReturns, 1) }
                    thread { actor(ReadHoldCellModel::end) }
                    thread { actor(ReadHoldCellModel::stop) }
                }
                post { actor(ReadHoldCellModel::runs) }
            }.addCustomScenario {
                // A receiver takes the stream over while the connection ends: it has every byte the reads left.
                initial { actor(ReadHoldCellModel::holds, 3) }
                parallel {
                    thread { actor(ReadHoldCellModel::end) }
                    thread {
                        actor(ReadHoldCellModel::read, 1)
                        actor(ReadHoldCellModel::receiverComes)
                    }
                }
            }.addCustomScenario {
                initial {
                    actor(ReadHoldCellModel::holds, 3)
                    actor(ReadHoldCellModel::lendsToBlock)
                }
                parallel {
                    thread { actor(ReadHoldCellModel::end) }
                    thread {
                        actor(ReadHoldCellModel::blockReturns, 1)
                        actor(ReadHoldCellModel::receiverComes)
                    }
                    thread { actor(ReadHoldCellModel::stop) }
                }
            }.threads(3)
            .actorsPerThread(3)
            .actorsBefore(1)
            .actorsAfter(1)
            .iterations(LincheckBudget.scaled(100))
            .invocationsPerIteration(LincheckBudget.scaled(5_000))
}

class ReadHoldCellSpec {
    fun holds(count: Int) = Unit

    fun lendsToBlock() = Unit

    fun lendsLastToBlock() = Unit

    fun end() = Unit

    fun runs() = Unit

    fun read(need: Int) = Unit

    fun blockReturns(take: Int) = Unit

    fun blockGrowsAndReturns(take: Int) = Unit

    fun receiverComes() = Unit

    fun stop() = Unit

    fun cancelsRead() = Unit
}

@Param(name = "count", gen = IntGen::class, conf = "1:4")
class ReadHoldCellLincheckTest : ReadHoldCellModel(forgetsLast = false) {
    @Test
    fun keptBytesAreSeenOnceNeverLostNeverSeenAfterTheBufferWentBackAndUnreadOnlyWhileKept() {
        options().check(this::class)
    }
}

/** The control: a last read's return that neither frees a buffer keeping nothing nor settles leaves it out. The model must catch it. */
@Param(name = "count", gen = IntGen::class, conf = "1:4")
class ReadHoldCellUnsettledLincheckTest : ReadHoldCellModel(forgetsLast = true) {
    @Test
    fun theModelCatchesAnEndedStreamsBufferNeverGivenBack() {
        assertFailsWith<LincheckAssertionError> { options().check(this::class) }
    }
}

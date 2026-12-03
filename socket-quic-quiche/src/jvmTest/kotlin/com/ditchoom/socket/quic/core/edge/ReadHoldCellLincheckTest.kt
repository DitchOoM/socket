@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.socket.quic.core.edge

import com.ditchoom.socket.quic.LincheckBudget
import org.jetbrains.lincheck.datastructures.IntGen
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Param
import org.jetbrains.lincheck.datastructures.Validate
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.test.Test

/**
 * The real [ReadHoldCell] ([HoldModel]) under every interleaving of the loop (holds bytes, lends them to a block, ends
 * the connection, frees a let-go buffer), the stream's one reader (a read after the end, a lent block's return) and
 * the caller's stop. A lent block may grow the buffer before it returns. The audit after each: no byte seen twice or
 * after the buffer went back, the end never answered while bytes it did not show were kept, no kept byte lost, the
 * buffer given back at most once and only the one a block last grew into, never grown once given back, and the stream
 * unread at the end exactly while its buffer keeps bytes.
 */
@Param(name = "count", gen = IntGen::class, conf = "1:4")
class ReadHoldCellLincheckTest {
    private val hold = HoldModel()

    @Operation(nonParallelGroup = "loop")
    fun holds(
        @Param(name = "count") count: Int,
    ) = hold.holds(count)

    @Operation(nonParallelGroup = "loop")
    fun lendsToBlock() = hold.lendsToBlock()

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

    @Operation(nonParallelGroup = "stopper")
    fun stop() = hold.stop()

    @Validate
    fun validate() {
        check(hold.seenTwice.load() == 0) { "a kept byte was seen by two reads" }
        check(hold.seenAfterFree.load() == 0) { "a kept byte was seen after the buffer went back" }
        check(hold.endBeforeBytes.load() == 0) { "a read was answered the end while bytes it was not shown were kept" }
        check(hold.freed.load() <= 1) { "the buffer went back twice" }
        check(hold.grewAfterFree.load() == 0) { "a block grew a buffer that had gone back" }
        check(!hold.gaveBackStale()) { "the buffer given back was not the one a block last grew into" }
        check(!hold.lost()) { "kept bytes were lost" }
        check(!hold.unreadWrong()) { "the stream's place among the unread ones disagrees with what its buffer keeps" }
    }

    @Test
    fun keptBytesAreSeenOnceNeverLostNeverSeenAfterTheBufferWentBackAndUnreadOnlyWhileKept() {
        ModelCheckingOptions()
            .sequentialSpecification(ReadHoldCellSpec::class.java)
            // The orders the end's publish and notice race with: a read after the end, a lent block's return, a stop.
            .addCustomScenario {
                initial { actor(ReadHoldCellLincheckTest::holds, 2) }
                parallel {
                    thread { actor(ReadHoldCellLincheckTest::end) }
                    thread {
                        actor(ReadHoldCellLincheckTest::read, 1)
                        actor(ReadHoldCellLincheckTest::read, 1)
                    }
                    thread { actor(ReadHoldCellLincheckTest::stop) }
                }
                post { actor(ReadHoldCellLincheckTest::runs) }
            }.addCustomScenario {
                initial {
                    actor(ReadHoldCellLincheckTest::holds, 3)
                    actor(ReadHoldCellLincheckTest::lendsToBlock)
                }
                parallel {
                    thread { actor(ReadHoldCellLincheckTest::end) }
                    thread {
                        actor(ReadHoldCellLincheckTest::blockReturns, 1)
                        actor(ReadHoldCellLincheckTest::read, 2)
                    }
                }
            }.addCustomScenario {
                initial { actor(ReadHoldCellLincheckTest::holds, 2) }
                parallel {
                    thread { actor(ReadHoldCellLincheckTest::end) }
                    thread { actor(ReadHoldCellLincheckTest::read, 2) }
                }
            }.addCustomScenario {
                // A receive's block grows the buffer while the connection ends and the caller stops the stream.
                initial {
                    actor(ReadHoldCellLincheckTest::holds, 3)
                    actor(ReadHoldCellLincheckTest::lendsToBlock)
                }
                parallel {
                    thread {
                        actor(ReadHoldCellLincheckTest::end)
                        actor(ReadHoldCellLincheckTest::runs)
                    }
                    thread {
                        actor(ReadHoldCellLincheckTest::blockGrowsAndReturns, 1)
                        actor(ReadHoldCellLincheckTest::read, 1)
                    }
                    thread { actor(ReadHoldCellLincheckTest::stop) }
                }
            }.threads(3)
            .actorsPerThread(3)
            .actorsBefore(1)
            .actorsAfter(1)
            .iterations(LincheckBudget.scaled(100))
            .invocationsPerIteration(LincheckBudget.scaled(5_000))
            .check(this::class)
    }
}

class ReadHoldCellSpec {
    fun holds(count: Int) = Unit

    fun lendsToBlock() = Unit

    fun end() = Unit

    fun runs() = Unit

    fun read(need: Int) = Unit

    fun blockReturns(take: Int) = Unit

    fun blockGrowsAndReturns(take: Int) = Unit

    fun stop() = Unit
}

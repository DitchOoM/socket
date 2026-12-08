package com.ditchoom.socket.quic.core.edge

import com.ditchoom.socket.quic.LincheckBudget
import com.ditchoom.socket.quic.core.observe.Landed
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Validate
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test

/**
 * A [LaneHand] between a lane block that returns a buffer and its caller that stops waiting, racing. The audit: the
 * buffer is freed exactly once, by the caller when the result landed before it left and by the hand's release when it
 * landed after, whichever side wins.
 *
 * The caller stops waiting once, as `within` closes its hand once.
 */
class LaneHandLincheckTest {
    private val freedByLane = AtomicInteger()
    private val freedByCaller = AtomicInteger()
    private val returned = AtomicInteger()
    private val callerLeft = AtomicInteger()
    private val hand = LaneHand<Buffer>(release = { it.free(freedByLane) })

    /** What the lane block makes: one buffer, to be freed once. */
    private class Buffer {
        fun free(by: AtomicInteger) {
            by.incrementAndGet()
        }
    }

    /** The lane runs the block, which returns its buffer. */
    @Operation(nonParallelGroup = "lane")
    suspend fun blockReturns() {
        hand.handOver { Buffer() }
        returned.incrementAndGet()
    }

    /** The caller stops waiting, once: a result that landed is its own to free. */
    @Operation(nonParallelGroup = "caller")
    fun callerLeaves() {
        if (!callerLeft.compareAndSet(0, 1)) return
        when (val closed = hand.close()) {
            is HandState.Landed -> closed.value.free(freedByCaller)
            is HandState.Left, is HandState.Failed -> Unit
        }
    }

    /** After every thread has finished. A caller always stops waiting: one that had not yet leaves now. */
    @Validate
    fun validate() {
        callerLeaves()
        val freed = freedByLane.get() + freedByCaller.get()
        if (freed != returned.get()) throw FreedNotOnce(returned.get(), freedByLane.get(), freedByCaller.get())
    }

    /** The blocks' buffers were not each freed once: [byLane] by the hand's release and [byCaller] by the caller. */
    class FreedNotOnce(
        val returned: Int,
        val byLane: Int,
        val byCaller: Int,
    ) : IllegalStateException(
            "$returned returned buffer(s) freed ${byLane + byCaller} times: $byLane by the lane's release, $byCaller by the caller",
        )

    @Test
    fun theBlocksResultIsFreedOnceWhicheverSideWins() {
        ModelCheckingOptions()
            .threads(2)
            .actorsPerThread(1)
            .actorsBefore(0)
            .actorsAfter(0)
            .iterations(LincheckBudget.scaled(10))
            .invocationsPerIteration(LincheckBudget.scaled(1_000))
            .check(this::class)
    }
}

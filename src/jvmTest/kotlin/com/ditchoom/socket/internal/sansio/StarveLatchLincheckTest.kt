package com.ditchoom.socket.internal.sansio

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.managed
import com.ditchoom.socket.internal.io.FactoryChunkMemory
import com.ditchoom.socket.internal.io.ReceiveChunk
import com.ditchoom.socket.internal.io.ReceiveChunkPool
import com.ditchoom.socket.sansio.GrantAsk
import com.ditchoom.socket.sansio.StarveLatch
import org.jetbrains.lincheck.LincheckAssertionError
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Validate
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertFailsWith

/**
 * A lane starved of receive chunks and a holder releasing one, model checked over the real [ReceiveChunkPool] and
 * [LaneSignal]: the lane asks for a chunk and, starved, parks; the holder lets its chunk go. [Validate]: a lane parked
 * and starved at the end means no chunk is free (else the release that freed it was a lost wake-up).
 *
 * [AskOnceModel] is the control: it flags that it waits but does not ask again, so a release between its ask and its
 * flag finds no flag and wakes nobody. It MUST fail.
 */
abstract class StarveModel {
    internal val signal = LaneSignal()
    internal val pool = ReceiveChunkPool(64, 1, FactoryChunkMemory(BufferFactory.managed()), ::recycledHook)
    private val held: ReceiveChunk = pool.acquire({ it }, { error("exhausted") }, { error("closed") })
    private val fed = AtomicBoolean()
    private val starved = AtomicBoolean()
    private val parked = AtomicBoolean()
    private val ended = AtomicBoolean()
    private val roused = AtomicInteger()
    private val rouse = Rouse { roused.incrementAndGet() }

    private fun recycledHook() = recycled()

    /** The pool's recycle hook. */
    internal abstract fun recycled()

    internal val ask =
        GrantAsk {
            pool.acquire({
                fed.set(true)
                PumpLane.Grant.Go
            }, { PumpLane.Grant.Starved }, { PumpLane.Grant.No })
        }

    internal abstract fun askOnce(): PumpLane.Grant

    @Operation
    fun release() = held.release()

    @Operation(nonParallelGroup = LANE)
    fun lane() {
        if (fed.get() || (parked.get() && roused.get() == 0)) return
        parked.set(false)
        roused.set(0)
        when (askOnce()) {
            PumpLane.Grant.Starved -> {
                starved.set(true)
                if (signal.takeOrPark(rouse) == 0) parked.set(true)
            }
            else -> starved.set(false)
        }
    }

    @Operation(nonParallelGroup = LANE)
    fun last() {
        ended.set(true)
    }

    @Validate
    fun aStarvedLaneIsParkedOnlyWhileNoChunkIsFree() {
        if (!ended.get() || fed.get()) return
        if (parked.get() && roused.get() == 0 && starved.get()) {
            val free = pool.acquire({ true }, { false }, { false })
            check(!free) { "lost wake-up: the lane is parked starved and a chunk is free" }
        }
    }

    companion object {
        const val LANE = "lane"
    }
}

class StarveLatchModel : StarveModel() {
    private val latch = StarveLatch(signal)

    override fun recycled() = latch.recycled()

    override fun askOnce(): PumpLane.Grant = latch.ask(ask)
}

class AskOnceModel : StarveModel() {
    private val starving = AtomicInteger()

    override fun recycled() {
        if (starving.compareAndSet(1, 0)) signal.post(PumpLane.RECYCLED)
    }

    override fun askOnce(): PumpLane.Grant {
        val first = ask.ask()
        if (first == PumpLane.Grant.Starved) starving.set(1)
        return first
    }
}

private fun starveOptions(): ModelCheckingOptions =
    ModelCheckingOptions()
        .iterations(0)
        .invocationsPerIteration(5000)
        .addCustomScenario {
            parallel {
                thread {
                    actor(StarveModel::lane)
                    actor(StarveModel::lane)
                }
                thread { actor(StarveModel::release) }
            }
            post { actor(StarveModel::last) }
        }

class StarveLatchLincheckTest {
    @Test
    fun aReleaseNeverLeavesAStarvedLaneParked() {
        starveOptions().check(StarveLatchModel::class.java)
    }

    @Test
    fun flaggingWithoutAskingAgainLosesAWakeUp() {
        val failure = assertFailsWith<LincheckAssertionError> { starveOptions().check(AskOnceModel::class.java) }
        assertContains(failure.message.orEmpty(), "lost wake-up")
    }
}

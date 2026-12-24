package com.ditchoom.quic.quiche.core.sched

import com.ditchoom.quic.quiche.LincheckBudget
import com.ditchoom.quic.quiche.core.testing.StillClock
import kotlinx.coroutines.Runnable
import org.jetbrains.lincheck.LincheckAssertionError
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Validate
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicIntegerArray
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.test.Test
import kotlin.test.assertFailsWith

/**
 * A lane its loop's thread runs, against that loop's stop: any thread queues a step, the loop passes, and the loop stops.
 * The audit: no two steps overlapped, every step ran exactly once, on the loop or off it, and the lane is idle.
 */
abstract class LoopLaneStopModel(
    private val stops: Stops,
) {
    enum class Stops {
        AsTheLoopDoes,

        /** The control: nothing runs what is ready once the loop stopped. */
        DropsWhatIsReady,
    }

    private val life = AtomicInteger()
    private val pool =
        HandlerPool(
            HandlerThreads.OnLoop(Runnable { }),
            "lincheck",
            ::testContained,
            clock = StillClock,
            offPool = { if (stops == Stops.AsTheLoopDoes) it.run() },
            watchSteps = { },
        )
    private val outbox = HandlerOutbox()
    private val lane = pool.lane(outbox, LaneName("lane"))
    private val queued = AtomicInteger()
    private val runs = AtomicIntegerArray(MAX_STEPS)
    private val inside = AtomicInteger()
    private val overlaps = AtomicInteger()

    private fun step(): Runnable {
        val id = queued.getAndIncrement()
        return Runnable {
            if (inside.incrementAndGet() != 1) overlaps.incrementAndGet()
            runs.incrementAndGet(id)
            inside.decrementAndGet()
        }
    }

    @Operation
    fun dispatch() = lane.dispatch(EmptyCoroutineContext, step())

    @Operation(nonParallelGroup = "loop")
    fun loopPass() {
        if (life.get() != 0) return
        outbox.begin()
        lane.dispatch(EmptyCoroutineContext, step())
        outbox.end()
    }

    @Operation(nonParallelGroup = "loop")
    fun loopStops() {
        if (!life.compareAndSet(0, 1)) return
        outbox.end()
        pool.stop()
    }

    @Validate
    fun validate() {
        if (life.get() == 0) outbox.end()
        check(overlaps.get() == 0) { "two steps overlapped" }
        for (i in 0 until queued.get()) check(runs.get(i) == 1) { "step $i ran ${runs.get(i)} times" }
        check(lane.claimNow() is LaneClaim.Idle)
        check(!pool.hasWork())
    }

    protected fun options(): ModelCheckingOptions =
        ModelCheckingOptions()
            .sequentialSpecification(LoopLaneStopSpec::class.java)
            .threads(3)
            .actorsPerThread(2)
            .actorsBefore(0)
            .actorsAfter(0)
            .iterations(LincheckBudget.scaled(40))
            .invocationsPerIteration(LincheckBudget.scaled(3_000))

    private companion object {
        const val MAX_STEPS = 64
    }
}

class LoopLaneStopLincheckTest : LoopLaneStopModel(Stops.AsTheLoopDoes) {
    @Test
    fun noStepIsLostRunTwiceOrRunAlongsideAnotherAsTheLoopStops() {
        options().check(this::class)
    }
}

/** The control: a stop after which nothing runs a step that comes late. The model must catch the step lost. */
class LoopLaneLostAtStopLincheckTest : LoopLaneStopModel(Stops.DropsWhatIsReady) {
    @Test
    fun theModelCatchesAStepLostToTheStop() {
        assertFailsWith<LincheckAssertionError> { options().check(this::class) }
    }
}

class LoopLaneStopSpec {
    fun dispatch() = Unit

    fun loopPass() = Unit

    fun loopStops() = Unit
}

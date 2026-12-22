package com.ditchoom.quic.quiche.core.sched

import com.ditchoom.quic.quiche.LincheckBudget
import com.ditchoom.quic.quiche.core.observe.MoveWhy
import com.ditchoom.quic.quiche.core.observe.StreamSide
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Runnable
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Validate
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * A stream's seat moves it between its loop and its workers while steps are dispatched to it from any thread: a wake from
 * the loop, a cancellation or a close from another. Each side runs its own steps one at a time, as a lane does; the
 * steer wants the other side after every step. The audit: no step of the stream ran beside another, none ran on one side
 * while an earlier one still waited on the other, and after a last drain every step dispatched ran once.
 */
internal abstract class SeatRaceHarness {
    private val loopSide = Side()
    private val workersSide = Side()
    private val running = AtomicInteger()
    private val dispatched = AtomicInteger()
    private val ran = AtomicInteger()

    /** Where the stream's steps go: the seat under test, or the control. */
    protected abstract fun seat(
        loop: CoroutineDispatcher,
        workers: CoroutineDispatcher,
        steer: Steer,
    ): CoroutineDispatcher

    /** Flips the side wanted at every step, so every step may move the stream. */
    private val steer =
        object : Steer {
            private var next = StreamSide.Workers

            override fun stepped(
                nanos: Long,
                at: Long,
                report: SeatReport,
            ): StreamSide =
                next.also {
                    next =
                        if (it == StreamSide.Loop) StreamSide.Workers else StreamSide.Loop
                }

            override fun steppedInPass(
                nanos: Long,
                report: SeatReport,
            ): StreamSide = stepped(nanos, 0L, report)
        }

    private val dispatcher = seat(loopSide, workersSide, steer)

    /** The seat's own hook, after each step: the real seat counts the step out; the control has none. */
    protected open fun stepped(dispatcher: CoroutineDispatcher) = (dispatcher as StreamSeat).stepped(0L, Long.MAX_VALUE, 0L)

    @Operation(nonParallelGroup = "loop")
    fun wakeFromLoop() = dispatch()

    @Operation
    fun cancelFromAnyThread() = dispatch()

    @Operation(nonParallelGroup = "loop")
    fun runOnLoop() {
        loopSide.runOne(workersSide)
    }

    @Operation(nonParallelGroup = "workers")
    fun runOnWorkers() {
        workersSide.runOne(loopSide)
    }

    @Validate
    fun validate() {
        while (loopSide.runOne(workersSide) || workersSide.runOne(loopSide)) Unit
        check(ran.get() == dispatched.get()) { "${ran.get()} of ${dispatched.get()} steps ran" }
    }

    private fun dispatch() {
        dispatched.incrementAndGet()
        dispatcher.dispatch(EmptyCoroutineContext, Runnable { ran.incrementAndGet() })
    }

    /** One side's lane: a queue its own thread runs one step at a time. */
    private inner class Side : CoroutineDispatcher() {
        val queue = ConcurrentLinkedQueue<Runnable>()

        override fun dispatch(
            context: kotlin.coroutines.CoroutineContext,
            block: Runnable,
        ) {
            queue.add(block)
        }

        fun runOne(other: Side): Boolean {
            val step = queue.poll() ?: return false
            check(running.incrementAndGet() == 1) { "two steps of the stream ran at once" }
            check(other.queue.isEmpty()) { "a step ran while an earlier one waited on the other side" }
            step.run()
            running.decrementAndGet()
            stepped(dispatcher)
            return true
        }
    }
}

internal class StreamSeatLincheckTest : SeatRaceHarness() {
    override fun seat(
        loop: CoroutineDispatcher,
        workers: CoroutineDispatcher,
        steer: Steer,
    ): CoroutineDispatcher = StreamSeat(loop, workers, StreamSide.Loop, steer, SeatLog.None, 0L)

    @Test
    fun aStreamMovesOnlyWhenNoneOfItsStepsIsQueuedOrRunning() = check(this::class.java)
}

/** The control: a seat that sends each step where the steer last wanted, queued or not. The model must catch it. */
internal class EagerSeatLincheckControl : SeatRaceHarness() {
    override fun seat(
        loop: CoroutineDispatcher,
        workers: CoroutineDispatcher,
        steer: Steer,
    ): CoroutineDispatcher = EagerSeat(loop, workers, steer)

    override fun stepped(dispatcher: CoroutineDispatcher) = (dispatcher as EagerSeat).stepped()

    @Test
    fun theModelCatchesAMoveWhileAStepIsQueued() {
        val caught = assertFailsWith<Throwable> { check(this::class.java) }
        val said = caught.message.orEmpty()
        assertTrue("waited on the other side" in said || "ran at once" in said, said)
    }

    private class EagerSeat(
        private val loop: CoroutineDispatcher,
        private val workers: CoroutineDispatcher,
        private val steer: Steer,
    ) : CoroutineDispatcher() {
        @Volatile private var side = StreamSide.Loop

        private val nobody =
            object : SeatReport {
                override fun moved(
                    to: StreamSide,
                    why: MoveWhy,
                ) = Unit

                override fun held(
                    on: StreamSide,
                    nanos: Long,
                ) = Unit
            }

        fun stepped() {
            side = steer.stepped(0L, 0L, nobody)
        }

        override fun dispatch(
            context: kotlin.coroutines.CoroutineContext,
            block: Runnable,
        ) = if (side == StreamSide.Loop) loop.dispatch(context, block) else workers.dispatch(context, block)
    }
}

private fun check(harness: Class<out SeatRaceHarness>) {
    ModelCheckingOptions()
        .sequentialSpecification(SeatRaceSpec::class.java)
        .threads(3)
        .actorsPerThread(3)
        .actorsBefore(1)
        .actorsAfter(0)
        .iterations(LincheckBudget.scaled(40))
        .invocationsPerIteration(LincheckBudget.scaled(3_000))
        .check(harness)
}

class SeatRaceSpec {
    fun wakeFromLoop() = Unit

    fun cancelFromAnyThread() = Unit

    fun runOnLoop() = Unit

    fun runOnWorkers() = Unit
}

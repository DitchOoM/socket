@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.quic.quiche.core.sched

import com.ditchoom.quic.quiche.core.testing.StillClock
import com.ditchoom.testkit.flight.recordedBlocking
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withTimeout
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.incrementAndFetch
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.seconds

/** A step handed to a lane its loop's thread runs, at each moment of that loop's stop: it runs exactly once, in order. */
class LoopHandlersTests {
    private val wakes = AtomicInt(0)
    private val ran = Channel<String>(Channel.UNLIMITED)

    private fun handlers(wake: () -> Unit = { }): LoopHandlers =
        LoopHandlers(
            Runnable {
                wakes.incrementAndFetch()
                wake()
            },
            "loop",
            1.seconds,
            clock = StillClock,
        )

    private fun LoopHandlers.lane(): HandlerLane = lane(LaneName("c"), ::testContained)

    private fun HandlerLane.hand(name: String) = dispatch(EmptyCoroutineContext, Runnable { ran.trySend(name) })

    private suspend fun expect(vararg names: String) {
        for (name in names) assertEquals(name, withTimeout(10.seconds) { ran.receive() })
        assertEquals(null, ran.tryReceive().getOrNull(), "nothing ran twice")
    }

    @Test
    fun aStepFromAnotherThreadWakesTheLoopAndRunsAtItsNextPass() =
        recordedBlocking {
            val loop = handlers()
            loop.lane().hand("a")
            assertEquals(1, wakes.load(), "the loop was woken")
            assertEquals(null, ran.tryReceive().getOrNull(), "only the loop's thread runs its lanes")
            loop.outbox.begin()
            loop.outbox.end()
            expect("a")
        }

    @Test
    fun aLoopThatStopsBetweenTheStepsPushAndItsLookForARescueLeavesNoStep() =
        recordedBlocking {
            // The wake runs between the push to the pool's queue and the look at whether the pool still runs lanes.
            val stop = ArrayList<LoopHandlers>()
            val loop = handlers { stop.single().stopped() }
            stop += loop
            loop.lane().hand("a")
            expect("a")
        }

    @Test
    fun aStepHandedBeforeTheStopAndOneAfterBothRun() =
        recordedBlocking {
            val loop = handlers()
            val lane = loop.lane()
            lane.hand("before")
            loop.stopped()
            expect("before")
            lane.hand("after")
            expect("after")
        }

    @Test
    fun aStepTheLoopsLastPassQueuedRunsBeforeTheStop() =
        recordedBlocking {
            val loop = handlers()
            val lane = loop.lane()
            loop.outbox.begin()
            lane.hand("in the pass")
            loop.outbox.end()
            loop.stopped()
            expect("in the pass")
        }

    @Test
    fun aLaneFirstAskedForOnceTheLoopStoppedStillRunsItsSteps() =
        recordedBlocking {
            val loop = handlers()
            loop.stopped()
            loop.lane().hand("a")
            expect("a")
        }

    @Test
    fun aStepThatThrowsEndsNeitherThePassNorTheStepsAfterIt() =
        recordedBlocking {
            val loop = handlers()
            val lane = loop.lane()
            lane.dispatch(EmptyCoroutineContext, Runnable { throw IllegalStateException("planted") })
            lane.hand("after")
            loop.outbox.begin()
            loop.outbox.end()
            expect("after")
        }

    /** Queues itself again each time it runs. */
    private class Endless(
        private val lane: HandlerLane,
    ) : Runnable {
        var ran = 0

        override fun run() {
            ran++
            lane.dispatch(EmptyCoroutineContext, this)
        }
    }

    @Test
    fun aPassRunsAtMostATurnOfABusyLaneAndEveryOtherReadyLane() =
        recordedBlocking {
            val loop = handlers()
            val busy = Endless(loop.lane())
            val quiet = loop.lane()
            loop.outbox.begin()
            busy.run()
            loop.outbox.end()
            assertEquals(1 + HandlerPool.LOOP_TURN_BUDGET, busy.ran, "one turn in one pass")
            assertEquals(true, loop.outbox.owed(), "the loop passes again at once")
            repeat(3) { pass ->
                loop.outbox.begin()
                quiet.hand("quiet $pass")
                loop.outbox.end()
                expect("quiet $pass")
                assertEquals(1 + (pass + 2) * HandlerPool.LOOP_TURN_BUDGET, busy.ran)
            }
        }

    @Test
    fun aLaneThatKeepsResumingItselfStillRunsTheStepsItsLoopAndOtherThreadsHandIt() =
        recordedBlocking {
            val loop = handlers()
            val lane = loop.lane()
            lane.dispatch(EmptyCoroutineContext, Endless(lane))
            repeat(2) {
                loop.outbox.begin()
                loop.outbox.end()
            }
            loop.outbox.begin()
            lane.hand("from the loop")
            loop.outbox.end()
            expect("from the loop")
            lane.hand("from elsewhere")
            loop.outbox.begin()
            loop.outbox.end()
            expect("from elsewhere")
        }
}

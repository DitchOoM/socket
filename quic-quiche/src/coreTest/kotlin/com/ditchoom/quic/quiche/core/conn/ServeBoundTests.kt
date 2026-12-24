package com.ditchoom.quic.quiche.core.conn

import com.ditchoom.io.loop.Nanos
import com.ditchoom.io.loop.pool.FixedPool
import com.ditchoom.quic.quiche.core.life.ConnEnd
import com.ditchoom.quic.quiche.core.life.Life
import com.ditchoom.quic.quiche.core.observe.LoopEnd
import com.ditchoom.quic.quiche.core.observe.OpPlace
import com.ditchoom.quic.quiche.core.sched.CallerLanes
import com.ditchoom.quic.quiche.core.sched.CallerSend
import com.ditchoom.quic.quiche.core.sched.HandlerOutbox
import com.ditchoom.quic.quiche.core.sched.HandlerPool
import com.ditchoom.quic.quiche.core.sched.HandlerThreads
import com.ditchoom.quic.quiche.core.sched.LaneName
import com.ditchoom.quic.quiche.core.sched.StreamSteer
import com.ditchoom.quic.quiche.core.sched.testContained
import com.ditchoom.quic.quiche.core.testing.ConnRig
import com.ditchoom.quic.quiche.core.testing.nativeBytes
import com.ditchoom.quic.quiche.core.udp.BatchLimits
import com.ditchoom.quic.quiche.core.udp.SendBatch
import kotlinx.coroutines.Runnable
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Whoever is inside a connection whose work never stops coming leaves off at its bound: the loop to its other connections until the next
 * pass, a caller to its own work, and the loop serves the rest. One thread, the loop's passes and the clock the test's own.
 */
class ServeBoundTests {
    private val rig =
        ConnRig(
            lanes =
                CallerLanes.Of(
                    FixedPool(1) { CallerSend(it, SendBatch(nativeBytes(1_500), BatchLimits(1, 1_500), lane = it + 1)) },
                ),
        )

    /** Work whose every run brings the next, as a peer or another thread that answers within a serve does; it takes [nanos]. */
    private inner class Chain(
        private val nanos: Long,
    ) : ConnWork() {
        var runs = 0
        var ended = 0

        override fun run(inside: Inside) {
            runs++
            rig.clock.at = Nanos(rig.clock.at.value + nanos)
            // Without a bound the chain would go on for ever: it ends, and the test fails.
            if (runs < CHAIN) rig.conn.submit(this)
        }

        override fun gone(end: ConnEnd) {
            ended++
        }
    }

    @Test
    fun aCallerServesAtMostATurnsRoundsAndTheLoopServesTheRest() {
        val chain = Chain(nanos = 0)
        rig.pass()
        assertEquals(OpPlace.InPlace, rig.conn.placed(chain, CallerPlace.MayEnter))
        assertEquals(HandlerPool.TURN_BUDGET, chain.runs, "serves by the caller")
        rig.pass()
        assertEquals(2 * HandlerPool.TURN_BUDGET, chain.runs, "the loop's next pass serves what the caller left, to its own bound")
    }

    @Test
    fun aCallerWhoseServesAreSlowLeavesOnceTheyTookALongStep() {
        val chain = Chain(nanos = StreamSteer.LONG_STEP_NANOS)
        rig.pass()
        rig.conn.submit(chain, CallerPlace.MayEnter)
        assertEquals(1, chain.runs, "serves by the caller")
        rig.pass()
        assertEquals(3, chain.runs, "the loop's next pass serves what the caller left, and leaves after a long step too")
    }

    @Test
    fun aLoopWhoseConnectionAlwaysHasMoreEndsItsPassAtTheBoundAndGoesOnInTheNext() {
        val chain = Chain(nanos = 0)
        rig.pass()
        rig.conn.submit(chain)
        repeat(3) { pass ->
            rig.pass()
            assertEquals((pass + 1) * HandlerPool.TURN_BUDGET, chain.runs, "serves after ${pass + 1} passes")
        }
    }

    @Test
    fun aHandlerBehindOneInsideTheConnectionRunsWithinTheSameTurn() {
        val chain = Chain(nanos = StreamSteer.LONG_STEP_NANOS)
        rig.pass()
        val pool = HandlerPool(HandlerThreads.Driven(1), "bound", ::testContained, clock = rig.clock)
        pool.enter()
        val lane = pool.lane(HandlerOutbox(), LaneName("lane"))
        var servedBefore = -1
        lane.dispatch(EmptyCoroutineContext, Runnable { rig.conn.submit(chain, CallerPlace.MayEnter) })
        lane.dispatch(EmptyCoroutineContext, Runnable { servedBefore = chain.runs })
        pool.worker(0).turn()
        assertEquals(1, servedBefore, "serves of the connection the next handler waited for")
        pool.stop()
        pool.leave()
    }

    @Test
    fun whatACallerLeftToALoopThatStoppedIsStillAnswered() {
        val chain = Chain(nanos = 0)
        rig.pass()
        // The loop stops while the caller is inside: the end is the caller's to run, and it leaves at its bound first.
        val stops =
            object : ConnWork() {
                override fun run(inside: Inside) {
                    rig.conn.submit(chain)
                    rig.loop.stopHere(LoopEnd.Closed)
                }

                override fun gone(end: ConnEnd) = Unit
            }
        rig.conn.submit(stops, CallerPlace.MayEnter)
        assertTrue(rig.conn.life() is Life.Over, "the connection ended: ${rig.conn.life()}")
        assertEquals(1, chain.ended, "the work that waited is told of the end")
    }

    private companion object {
        const val CHAIN = 10_000
    }
}

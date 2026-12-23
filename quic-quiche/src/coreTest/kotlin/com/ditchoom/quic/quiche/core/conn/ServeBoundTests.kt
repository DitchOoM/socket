package com.ditchoom.quic.quiche.core.conn

import com.ditchoom.io.loop.Nanos
import com.ditchoom.io.loop.pool.FixedPool
import com.ditchoom.quic.quiche.core.life.ConnEnd
import com.ditchoom.quic.quiche.core.sched.CallerLanes
import com.ditchoom.quic.quiche.core.sched.CallerSend
import com.ditchoom.quic.quiche.core.sched.HandlerPool
import com.ditchoom.quic.quiche.core.testing.ConnRig
import com.ditchoom.quic.quiche.core.testing.nativeBytes
import com.ditchoom.quic.quiche.core.udp.BatchLimits
import com.ditchoom.quic.quiche.core.udp.SendBatch
import kotlin.test.Test
import kotlin.test.assertEquals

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
    fun aLoopWhoseConnectionAlwaysHasMoreEndsItsPassAtTheBoundAndGoesOnInTheNext() {
        val chain = Chain(nanos = 0)
        rig.pass()
        rig.conn.submit(chain)
        repeat(3) { pass ->
            rig.pass()
            assertEquals((pass + 1) * HandlerPool.TURN_BUDGET, chain.runs, "serves after ${pass + 1} passes")
        }
    }

    private companion object {
        const val CHAIN = 10_000
    }
}

package com.ditchoom.quic.quiche.core.loop

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.io.loop.Nanos
import com.ditchoom.io.loop.NextDue
import com.ditchoom.io.loop.Poller
import com.ditchoom.io.loop.ReadyTokens
import com.ditchoom.io.loop.SocketRef
import com.ditchoom.io.loop.WakeCause
import com.ditchoom.io.loop.WriteInterest
import com.ditchoom.io.loop.pool.FixedPool
import com.ditchoom.quic.quiche.core.edge.IdleReadBank
import com.ditchoom.quic.quiche.core.edge.ReadAnswer
import com.ditchoom.quic.quiche.core.testing.VirtualClock
import com.ditchoom.quic.quiche.core.testing.nativeBytes
import com.ditchoom.quic.quiche.core.udp.BatchLimits
import com.ditchoom.quic.quiche.core.udp.ReceiveBatch
import com.ditchoom.quic.quiche.core.udp.ReceiveBuffer
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * A real loop sweeps its bank through its own port, on a held clock: the bank asks for a sweep when it first keeps a buffer, the loop's
 * deadline fires in the pass that finds it due, and a buffer that rested through two such passes is freed. No sleep: time is the test's.
 */
class LoopIdleSweepTests {
    @Test
    fun aLoopSweepsItsBankInThePassesAfterEachPeriodAndGivesBackWhatRested() {
        val clock = VirtualClock()
        val bank = IdleReadBank(3)
        val loop =
            Loop(
                id = 1,
                name = "idle-sweep-test",
                poller = QuietPoller(),
                clock = clock,
                receive = ReceiveBatch(FixedPool(1) { ReceiveBuffer(it, nativeBytes(1500)) }, BatchLimits(1, 1500)),
                freeOnStop = { },
                idle = bank,
            )
        repeat(3) { assertTrue(bank.park(ReadAnswer.Data(BufferFactory.managed().allocate(16.bytes)))) }
        val period = IdleReadBank.IDLE_PERIOD_NANOS
        clock.at = Nanos(period - 1)
        loop.pass(clock.at)
        assertTrue(
            bank.claim(1) is ReadAnswer.Data,
            "a pass before the period is over sweeps nothing (and the buffer is only taken, then parked again)",
        )
        // The claim above took one: park it back so three rest again, but it rested only since now.
        clock.at = Nanos(period)
        val due = loop.pass(clock.at)
        assertTrue(due != NextDue.None, "the next sweep is armed on the loop's own port after the first one marked what it found")
        clock.at = Nanos(2 * period)
        loop.pass(clock.at)
        var held = 0
        while (bank.claim(1) is ReadAnswer.Data) held++
        assertEquals(0, held, "two passes a period apart give back every buffer that rested through both")
    }

    private class QuietPoller : Poller {
        override fun add(
            socket: SocketRef,
            token: Int,
        ) = Unit

        override fun remove(token: Int) = Unit

        override fun interest(
            token: Int,
            write: WriteInterest,
        ) = Unit

        override fun await(
            until: NextDue,
            ready: ReadyTokens,
            now: Nanos,
        ): WakeCause = WakeCause.Woken

        override fun wake() = Unit

        override fun close() = Unit
    }
}

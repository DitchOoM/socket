package com.ditchoom.quic.quiche.core.loop

import com.ditchoom.io.loop.Nanos
import com.ditchoom.io.loop.NextDue
import com.ditchoom.io.loop.Poller
import com.ditchoom.io.loop.ReadyTokens
import com.ditchoom.io.loop.SocketRef
import com.ditchoom.io.loop.WakeCause
import com.ditchoom.io.loop.WriteInterest
import com.ditchoom.io.loop.pool.FixedPool
import com.ditchoom.quic.quiche.core.observe.LoopEnd
import com.ditchoom.quic.quiche.core.testing.ConnRig
import com.ditchoom.quic.quiche.core.testing.EchoQuiche
import com.ditchoom.quic.quiche.core.testing.FakeIo
import com.ditchoom.quic.quiche.core.testing.VirtualClock
import com.ditchoom.quic.quiche.core.testing.nativeBytes
import com.ditchoom.quic.quiche.core.udp.BatchLimits
import com.ditchoom.quic.quiche.core.udp.DatagramBatchIo
import com.ditchoom.quic.quiche.core.udp.ReceiveBatch
import com.ditchoom.quic.quiche.core.udp.ReceiveBuffer
import com.ditchoom.quic.quiche.core.udp.SocketClosed
import kotlinx.coroutines.Runnable
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * A loop's stop releases each thing it owns once: run again after it stopped, or failing partway through its stop,
 * it never reaches a released poller, socket or memory a second time.
 */
class LoopStopTests {
    @Test
    fun aStoppedLoopRunAgainReleasesNothingTwice() {
        val poller = CountingPoller()
        var freed = 0
        val loop = loop(poller, { freed++ })
        var thens = 0
        loop.close(Runnable { thens++ })
        loop.run()
        loop.close(Runnable { thens++ })
        loop.run()
        assertEquals(1, poller.closes, "the poller is closed once")
        assertEquals(1, freed, "the loop's memory is freed once")
        assertEquals(2, thens, "each close's continuation runs once")
    }

    @Test
    fun aPollerWhoseCloseThrowsIsClosedOnceAndTheRestOfTheStopStillRuns() {
        val poller = CountingPoller(closeThrows = true)
        var freed = 0
        val loop = loop(poller, { freed++ })
        var thens = 0
        loop.close(Runnable { thens++ })
        loop.run()
        assertEquals(1, poller.closes)
        assertEquals(1, freed, "the memory is freed although the poller's close threw")
        assertEquals(1, thens, "the close's continuation runs although the stop failed")
    }

    @Test
    fun aFreeThatThrowsIsNotRunAgainAndThePollerIsNotClosedAgain() {
        val poller = CountingPoller()
        var freed = 0
        val loop =
            loop(
                poller,
                {
                    freed++
                    throw IllegalStateException("injected")
                },
            )
        loop.close(Runnable { })
        loop.run()
        assertEquals(1, poller.closes)
        assertEquals(1, freed)
    }

    @Test
    fun aSocketWhoseCloseThrowsIsClosedOnceAndTheOtherReleasesStillRun() {
        val io = ThrowingCloseIo()
        val poller = CountingPoller()
        val rig = ConnRig(EchoQuiche(), io = io, poller = poller)
        rig.loop.close(Runnable { })
        rig.loop.run()
        assertEquals(1, io.closes, "the socket is closed once")
        assertEquals(1, poller.closes)
    }

    @Test
    fun aStoppedLoopClosesItsIdleBufferBankOnceAndNoSecondTimeAfterARerun() {
        val idle = CountingIdle()
        val loop = loop(CountingPoller(), { }, idle)
        assertEquals(1, idle.armed, "the loop hands the bank its timer once, when it is made")
        loop.close(Runnable { })
        loop.run()
        loop.close(Runnable { })
        loop.run()
        assertEquals(1, idle.closes, "the bank is closed once, with the loop's stop")
    }

    private class CountingIdle : LoopIdle {
        var armed = 0
        var closes = 0

        override fun armedBy(arm: (Long) -> Unit) {
            armed++
        }

        override fun sweep() = Unit

        override fun close() {
            closes++
        }

        override fun resting() = 0
    }

    private fun loop(
        poller: Poller,
        freeOnStop: (LoopEnd) -> Unit,
        idle: LoopIdle = NoIdle,
    ): Loop =
        Loop(
            id = 1,
            name = "stop-test",
            poller = poller,
            clock = VirtualClock(),
            receive = ReceiveBatch(FixedPool(1) { ReceiveBuffer(it, nativeBytes(1500)) }, BatchLimits(1, 1500)),
            freeOnStop = freeOnStop,
            idle = idle,
        )
}

/** A poller that counts its closes and, when asked to, throws from the first. */
private class CountingPoller(
    private val closeThrows: Boolean = false,
) : Poller {
    var closes = 0
        private set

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

    override fun close() {
        closes++
        if (closeThrows) throw IllegalStateException("injected")
    }
}

/** A socket whose close counts and throws. */
private class ThrowingCloseIo(
    private val inner: FakeIo = FakeIo(),
) : DatagramBatchIo by inner {
    var closes = 0
        private set

    override fun close(): SocketClosed {
        closes++
        throw IllegalStateException("injected")
    }
}

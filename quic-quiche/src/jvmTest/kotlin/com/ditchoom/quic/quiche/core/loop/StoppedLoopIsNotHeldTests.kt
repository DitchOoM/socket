package com.ditchoom.quic.quiche.core.loop

import com.ditchoom.io.loop.Nanos
import com.ditchoom.io.loop.NextDue
import com.ditchoom.io.loop.Poller
import com.ditchoom.io.loop.PollerAnswer
import com.ditchoom.io.loop.ReadyTokens
import com.ditchoom.io.loop.SocketRef
import com.ditchoom.io.loop.WakeCause
import com.ditchoom.io.loop.WriteInterest
import com.ditchoom.io.loop.pool.FixedPool
import com.ditchoom.quic.quiche.core.testing.VirtualClock
import com.ditchoom.quic.quiche.core.testing.nativeBytes
import com.ditchoom.quic.quiche.core.udp.BatchLimits
import com.ditchoom.quic.quiche.core.udp.ReceiveBatch
import com.ditchoom.quic.quiche.core.udp.ReceiveBuffer
import com.ditchoom.trace.FlightEvidence
import com.ditchoom.trace.KeepStart
import com.ditchoom.trace.LoopRead
import com.ditchoom.trace.StartedLoop
import kotlinx.coroutines.Runnable
import java.lang.ref.WeakReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/**
 * The evidence a recorded test keeps lists every loop it started. One that stopped is listed by what it said last, and no longer
 * held: a test that started 2,000 of them kept each one's connections and copy slots, which filled a 512 MB heap on CI.
 */
class StoppedLoopIsNotHeldTests {
    @Test
    fun aListedLoopAnswersOnceStoppedAndIsCollected() {
        val start = FlightEvidence.keep()
        try {
            val loop = startedAndStopped()
            repeat(GC_TRIES) {
                if (loop.get() != null) {
                    System.gc()
                    Thread.sleep(20)
                }
            }
            assertEquals(null, loop.get(), "a stopped loop is still held while the evidence is kept")
            val listed = FlightEvidence.kept().filterIsInstance<StartedLoop>().single { it.name == NAME }
            assertIs<LoopRead.Stopped>(listed.loop.ask().read())
        } finally {
            if (start == KeepStart.Started) FlightEvidence.release()
        }
    }

    private fun startedAndStopped(): WeakReference<Loop> {
        val loop =
            Loop(
                id = 1,
                name = NAME,
                poller = AlwaysWoken,
                clock = VirtualClock(),
                receive = ReceiveBatch(FixedPool(1) { ReceiveBuffer(it, nativeBytes(1500)) }, BatchLimits(1, 1500)),
                freeOnStop = { },
            )
        loop.close(Runnable { })
        loop.run()
        return WeakReference(loop)
    }

    private object AlwaysWoken : Poller {
        override fun add(
            socket: SocketRef,
            token: Int,
        ): PollerAnswer = PollerAnswer.Taken

        override fun remove(token: Int) = Unit

        override fun interest(
            token: Int,
            write: WriteInterest,
        ): PollerAnswer = PollerAnswer.Taken

        override fun await(
            until: NextDue,
            ready: ReadyTokens,
            now: Nanos,
        ): WakeCause = WakeCause.Woken

        override fun wake() = Unit

        override fun close() = Unit
    }

    private companion object {
        const val NAME = "stopped-not-held"

        /** Collections asked for at most: 5 s. */
        const val GC_TRIES = 250
    }
}

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.quic.QuicError
import com.ditchoom.quic.quiche.core.conn.CallerPlace
import com.ditchoom.quic.quiche.core.conn.Conn
import com.ditchoom.quic.quiche.core.conn.ConnWork
import com.ditchoom.quic.quiche.core.conn.Inside
import com.ditchoom.quic.quiche.core.life.ConnEnd
import com.ditchoom.quic.quiche.core.loop.LoopSet
import com.ditchoom.quic.quiche.core.sched.SendRule
import com.ditchoom.quic.quiche.core.testing.RealClock
import com.ditchoom.quic.quiche.core.testing.RealTime
import com.ditchoom.quic.quiche.core.testing.testNetStack
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.testshared.AllocationWindows
import com.ditchoom.testsuite.quic.skipOnMissingNativeLib
import java.lang.management.ManagementFactory
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

private val realClock = RealClock(RealTime.Cost)

/**
 * What the caller's thread allocates to enter an idle connection, serve it and leave: one preallocated work item is
 * submitted over and over, so anything counted is the in-place path's own.
 */
class CallerInPlaceAllocationTests {
    /** Loops whose sockets lend callers lanes, whatever this host's own rule. */
    private val loops = LoopSet(1, clock = realClock, sends = SendRule.InPlace, stack = testNetStack)

    @AfterTest
    fun closeLoops() = loops.close()

    @Test
    fun enteringServingAndLeavingAConnectionAllocatesNothingOnTheCallersThread() =
        recordedBlocking {
            skipOnMissingNativeLib(CallerInPlaceAllocationTests::class) {
                withEchoServer(realClock) { port ->
                    val client = connectCore(realClock, port, loops = loops)
                    val measured = CompletableFuture<Double>()
                    val caller =
                        Thread {
                            val work = CountingWork()
                            val bytes = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean
                            repeat(WARM_UP) { submitAndWait(client.conn, work) }
                            val smallest =
                                AllocationWindows.smallestOf(
                                    ROUNDS,
                                ) { repeat(MEASURED / ROUNDS) { submitAndWait(client.conn, work) } }
                            measured.complete(smallest.toDouble() / (MEASURED / ROUNDS))
                        }
                    caller.name = "test-caller"
                    caller.start()
                    val perEntry = measured.get(60, TimeUnit.SECONDS)
                    println(
                        "[core in-place allocation] %.2f bytes per entry on the caller's thread; entered in place %d of %d".format(
                            perEntry,
                            client.conn.counts.enteredInPlace,
                            WARM_UP + MEASURED,
                        ),
                    )
                    assertTrue(perEntry < 1.0, "the caller's thread allocated %.2f bytes per in-place entry".format(perEntry))
                    client.connection.close(QuicError.NoError)
                }
            }
        }

    /** Submits [work] and returns once it has run, on whichever thread ran it. */
    private fun submitAndWait(
        conn: Conn,
        work: CountingWork,
    ) {
        val target = work.ran + 1
        conn.submit(work, CallerPlace.MayEnter)
        while (work.ran < target) Thread.onSpinWait()
    }

    private class CountingWork : ConnWork() {
        @Volatile
        var ran = 0L

        override fun run(inside: Inside) {
            ran++
        }

        override fun gone(end: ConnEnd) = assertEquals(0, 1, "the connection was released under the test")
    }

    private companion object {
        const val WARM_UP = 20_000
        const val MEASURED = 20_000
        const val ROUNDS = 4
    }
}

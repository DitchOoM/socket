package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.bytes
import com.ditchoom.io.writeFully
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.forServer
import com.ditchoom.quic.quiche.OwnedStream
import com.ditchoom.quic.quiche.ScopedReadResult
import com.ditchoom.quic.quiche.core.conn.CallerPlace
import com.ditchoom.quic.quiche.core.conn.Conn
import com.ditchoom.quic.quiche.core.conn.ConnWork
import com.ditchoom.quic.quiche.core.conn.Inside
import com.ditchoom.quic.quiche.core.conn.LoopMemory
import com.ditchoom.quic.quiche.core.demux.withCoreEchoServer
import com.ditchoom.quic.quiche.core.life.ConnEnd
import com.ditchoom.quic.quiche.core.loop.LoopSet
import com.ditchoom.quic.quiche.core.sched.SendRule
import com.ditchoom.quic.quiche.core.testing.RealClock
import com.ditchoom.quic.quiche.core.testing.RealTime
import com.ditchoom.quic.quiche.core.testing.testNetStack
import com.ditchoom.quic.quiche.read
import com.ditchoom.quic.read
import com.ditchoom.quic.tuning.CongestionControl
import com.ditchoom.quic.tuning.FlowControl
import com.ditchoom.quic.tuning.InitialCongestionWindow
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.testshared.AllocationWindows
import com.ditchoom.testsuite.quic.skipOnMissingNativeLib
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

private val realClock = RealClock(RealTime.Cost)

/**
 * A caller held inside a connection while a download keeps arriving: the loop copies every datagram for it, past the
 * loop's [LoopMemory.COPY_SLOTS], and the caller runs those copies before it leaves. Running them allocates nothing on
 * its thread up to [LoopMemory.COPY_CAP]: a slot made on use is given back and kept, not freed into a buffer pool.
 * Run 47509845532's full-speed datagram reader paid a pool node (24 B) for each copy past the 64th, 137 B a batch.
 */
class CallerCopyAllocationTests {
    /** Loops whose sockets lend callers lanes, whatever this host's own rule. */
    private val loops = LoopSet(1, clock = realClock, sends = SendRule.InPlace, stack = testNetStack)

    @AfterTest
    fun closeLoops() = loops.close()

    @Test
    fun aCallerRunningTheCopiesMadeWhileItHeldTheConnectionAllocatesNothingUpToTheCap() =
        recordedBlocking {
            skipOnMissingNativeLib(CallerCopyAllocationTests::class) {
                val bursts = Channel<Unit>(Channel.UNLIMITED)
                withCoreEchoServer(
                    realClock,
                    options = senderOptions.forServer(),
                    unsolicited = {
                        val stream = openStream()
                        repeat(WARM_UPS + ROUNDS) {
                            bursts.receive()
                            stream.writeFully(bytes(BURST_BYTES), 30.seconds)
                        }
                    },
                ) { server ->
                    val client = connectCore(realClock, server.port, loops = loops, options = creditedClientOptions)
                    bursts.send(Unit)
                    val stream = client.connection.acceptStream()
                    readExactly(stream, BURST_BYTES)
                    repeat(WARM_UPS - 1) {
                        bursts.send(Unit)
                        readExactly(stream, BURST_BYTES)
                    }
                    val holds = LinkedBlockingQueue<Hold>()
                    val caller = caller(holds)
                    val rounds =
                        List(ROUNDS) {
                            val round = held(client.conn, holds) { bursts.send(Unit) }
                            readExactly(stream, BURST_BYTES)
                            round
                        }
                    caller.join()
                    println("[core caller copies] ${rounds.joinToString { "${it.copies} copies ${it.bytes} B" }}")
                    for (round in rounds) {
                        assertTrue(
                            round.copies in (LoopMemory.COPY_SLOTS + 1)..LoopMemory.COPY_CAP,
                            "a hold made ${round.copies} copies; the test needs more than ${LoopMemory.COPY_SLOTS} and at most " +
                                "${LoopMemory.COPY_CAP}",
                        )
                    }
                    // The least of the rounds: a JIT compile request (64 B) and the thread's first round (up to 456 B on JNI and
                    // FFM, then 0 B a round on the same thread) are charged to one round, never to every round.
                    assertEquals(0L, rounds.minOf { it.bytes }, "bytes the caller allocated running the copies, per round: $rounds")
                    client.connection.close(QuicError.NoError)
                }
            }
        }

    /** One hold: how many datagrams were copied while the caller held, and what its thread allocated from release to leaving. */
    private data class Round(
        val copies: Long,
        val bytes: Long,
    )

    /**
     * Holds [conn] on [CALLER], one thread for every round (a thread's first round costs it once),
     * asks for a burst, waits for its copies, then lets the caller run them and leave.
     */
    private suspend fun held(
        conn: Conn,
        holds: LinkedBlockingQueue<Hold>,
        ask: suspend () -> Unit,
    ): Round {
        val hold = Hold(conn)
        holds.put(hold)
        assertTrue(hold.entered.await(10, TimeUnit.SECONDS), "a caller entered the connection")
        val before = conn.counts.datagramsCopied
        ask()
        val copied = withTimeoutOrNull(10.seconds) { while (conn.counts.datagramsCopied - before < WANTED_COPIES) delay(1) }
        val copies = conn.counts.datagramsCopied - before
        assertTrue(copied != null, "a held caller had $copies copies in 10 s; the test needs $WANTED_COPIES")
        hold.release.countDown()
        assertTrue(hold.done.await(10, TimeUnit.SECONDS), "the caller left the connection")
        return Round(copies, hold.bytes)
    }

    /**
     * The caller's thread: each [Hold] it is handed, it submits until it is inside, and notes what it allocated by leaving. The loop runs
     * the first submission of every hold, as it may run any: the hold declines there, and is submitted again.
     */
    private fun caller(holds: LinkedBlockingQueue<Hold>) =
        Thread {
            repeat(ROUNDS) {
                val hold = holds.take()
                var place = CallerPlace.HandToLoop
                while (hold.entered.count > 0) {
                    val target = hold.ran.get() + 1
                    hold.conn.submit(hold, place)
                    // Only this thread enters, inside that call: a hold the loop ran has no mark.
                    if (hold.entered.count == 0L) hold.bytes = hold.mark.bytesSince(0)
                    place = CallerPlace.MayEnter
                    while (hold.ran.get() < target) Thread.onSpinWait()
                }
                hold.done.countDown()
            }
        }.apply {
            name = CALLER
            start()
        }

    private suspend fun readExactly(
        stream: OwnedStream,
        size: Int,
    ) {
        var got = 0
        withTimeout(30.seconds) {
            while (got < size) {
                val read =
                    stream.read(10.seconds) {
                        got += it.remaining()
                        it.position(it.limit())
                    }
                assertTrue(read is ScopedReadResult.Data<*>, "the download ended at $got of $size bytes: $read")
            }
        }
    }

    private fun bytes(size: Int) =
        BufferFactory.Default.allocate(size.bytes).apply {
            position(size)
            resetForRead()
        }

    /** Work that keeps its caller inside until released, then notes what its thread had allocated; on the loop it declines. */
    private class Hold(
        val conn: Conn,
    ) : ConnWork() {
        val entered = CountDownLatch(1)
        val done = CountDownLatch(1)
        val release = CountDownLatch(1)
        val ran = AtomicInteger()

        // A TOTAL per hold, by design: the bytes the caller's thread allocated from release to leaving are one hold's own, and the
        // test judges each hold's total by the smallest of its ROUNDS holds (a hold cannot be repeated inside itself).
        @Volatile
        lateinit var mark: AllocationWindows.TotalMark

        @Volatile
        var bytes = 0L

        override fun run(inside: Inside) {
            ran.incrementAndGet()
            if (Thread.currentThread().name != CALLER) return
            entered.countDown()
            release.await()
            mark = AllocationWindows.totalMarkOn(Thread.currentThread().id)
        }

        override fun gone(end: ConnEnd) = Unit
    }

    private companion object {
        const val CALLER = "copy-holder"

        /** Bursts read before the first hold: 8 MB through the read path, one burst in flight at a time. */
        const val WARM_UPS = 8
        const val BURST_BYTES = 1_000_000
        const val ROUNDS = 4

        /** 1.2 MB in the 1200-byte datagrams a path starts with: a whole burst, headers included, goes out while the caller holds. */
        const val SENDER_WINDOW_PACKETS = 1000L

        /** Every byte the server sends: the client's credit covers it all. */
        const val ALL_BYTES = (WARM_UPS + ROUNDS) * BURST_BYTES.toLong()

        /**
         * The server's window carries a whole burst from the start, and Reno shrinks it only on a loss, which a burst within
         * it never makes: a held client sends no ACK, so a burst gets no more than the window. The engine's default, BBR2,
         * sizes its window from its own samples: 47 to 81 KB on run 47563783496's JNI lanes, 35 to 60 datagrams against
         * the 128 a hold waits for, so the wait timed out; 131 to 950 KB on a Mac Studio, 298 to 801 KB on 4 Linux cores.
         */
        val senderOptions =
            coreTestOptions
                .withCongestionControl(CongestionControl.Reno)
                .withInitialCongestionWindow(
                    (InitialCongestionWindow.Packets.of(SENDER_WINDOW_PACKETS) as InitialCongestionWindow.Packets.Made.Ok).window,
                )

        /** Credit for every byte from the start: a held client owes no MAX_DATA or MAX_STREAM_DATA. */
        val creditedClientOptions =
            acceptingClientOptions.withFlowControl(
                FlowControl.Default.withInitialMaxData(ALL_BYTES.bytes).withInitialMaxStreamDataBidiRemote(ALL_BYTES.bytes),
            )

        /** Twice the loop's own slots: past them every copy takes a slot made on use. */
        const val WANTED_COPIES = 2L * LoopMemory.COPY_SLOTS
    }
}

package com.ditchoom.quic.quiche.trace

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.deterministic
import com.ditchoom.io.Clocks
import com.ditchoom.quic.quiche.PathKey
import com.ditchoom.quic.quiche.core.conn.Qlog
import com.ditchoom.quic.quiche.core.edge.ChainHome
import com.ditchoom.quic.quiche.core.edge.EdgeState
import com.ditchoom.quic.quiche.core.edge.EdgeWatch
import com.ditchoom.quic.quiche.core.edge.TicketHome
import com.ditchoom.quic.quiche.core.testing.HandClock
import com.ditchoom.quic.quiche.core.testing.nativeBytes
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.trace.TraceDirection
import com.ditchoom.trace.TraceEvent
import com.ditchoom.trace.TraceSink
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import java.util.Collections
import java.util.concurrent.CountDownLatch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.nanoseconds
import kotlin.time.Duration.Companion.seconds

/** A sink that never returns costs its own recording and nobody else's: not their events, and not their closes. */
class StuckSinkTests {
    private val peer = PathKey(4, 1, 0L, 1L)

    private fun event(n: Int) = TraceEvent.Error(n.toLong().nanoseconds, "test.Event", "event-$n")

    /** The application's sink that holds whoever calls it until [release]. */
    private class Stuck : TraceSink {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)

        override fun emit(event: TraceEvent) {
            entered.countDown()
            release.await()
        }
    }

    /** The clock never moves: a flush that waited for the stuck sink would never return. */
    @Test
    fun aStuckSinkHoldsUpNoOtherSinksCloseAndTakesNoneOfItsEvents(): Unit =
        recordedBlocking {
            val clock = HandClock()
            val queue = TraceDeliveryQueue(Dispatchers.IO, clock.clocks(), nativeBytes(MEMORY), ENTRIES)
            val stuck = Stuck()
            val a = OffLoopTraceSink(stuck, queue)
            val heard = Collections.synchronizedList(mutableListOf<TraceEvent>())
            val b = OffLoopTraceSink({ heard += it }, queue)
            try {
                a.emit(event(0))
                stuck.entered.await()
                val datagrams = b.datagrams(peer)
                val bytes = nativeBytes(DATAGRAM)
                for (round in 0 until ROUNDS) {
                    // Each round fills the queue anew with the stuck sink's events; the flush of the other one lets it take them.
                    repeat(ENTRIES / 2) { a.emit(event(it)) }
                    b.emit(event(round))
                    datagrams.datagram(TraceDirection.Out, round.toLong(), bytes, 0, DATAGRAM)
                    assertTrue(withTimeout(HANG_GUARD) { b.flush(5.seconds) })
                }
                assertEquals((0 until ROUNDS).flatMap { listOf(it, it) }, heard.map { it.at.inWholeNanoseconds.toInt() })
                assertEquals(ROUNDS, heard.count { it is TraceEvent.DgramOut }, "with their bytes: $heard")
            } finally {
                stuck.release.countDown()
            }
        }

    /** Every thread of `Dispatchers.IO` is taken by the application; the close still waits its limit and no longer. */
    @Test
    fun aCloseWaitsItsLimitThoughEveryThreadOfTheIoDispatcherIsStuck(): Unit =
        recordedBlocking {
            val threads = maxOf(64, Runtime.getRuntime().availableProcessors())
            val clock = HandClock()
            val stuck = Stuck()
            val memory = (TraceMemory.of(memoryOfItsOwn(), clock.clocks()) as TraceMemory.Made.Ok<TraceMemory>).value
            val capture =
                TraceCapture.On(
                    QuicTraceRecorder(memory.sinkFor(stuck), Clocks.System.marks.markNow()),
                    memory = memory,
                )
            val release = CountDownLatch(1)
            try {
                capture.recorder.record(event(0))
                stuck.entered.await()
                // The dispatcher serves in order: whatever is given to it after these waits for one of them.
                repeat(threads) { CoroutineScope(Dispatchers.IO).launch { release.await() } }
                val edge =
                    EdgeState(
                        BufferFactory.deterministic().allocate(ALPN.bytes),
                        capture,
                        TicketHome.NotKept,
                        ChainHome.NotKept,
                        watch = EdgeWatch(Clocks.System.marks),
                    )
                edge.released(Qlog.None)
                withTimeout(HANG_GUARD) {
                    val time =
                        launch {
                            while (true) {
                                clock.awaitAnySleeping()
                                clock.advance(RecorderSink.FLUSH_BOUND)
                            }
                        }
                    edge.freed.await()
                    time.cancel()
                }
            } finally {
                release.countDown()
                stuck.release.countDown()
                capture.letGo()
            }
        }

    private companion object {
        const val MEMORY = 1024 * 1024
        const val ENTRIES = 64
        const val DATAGRAM = 1024
        const val ROUNDS = 8
        const val ALPN = 32
        val HANG_GUARD = 60.seconds
    }
}

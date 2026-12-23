package com.ditchoom.quic.quiche

import com.ditchoom.quic.quiche.trace.OffLoopTraceSink
import com.ditchoom.quic.quiche.trace.TraceDeliveryQueue
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.trace.TraceEvent
import com.ditchoom.trace.TraceSink
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.nanoseconds
import kotlin.time.Duration.Companion.seconds

/**
 * [OffLoopTraceSink]: the application's trace sink is called off the thread that records, in order, and
 * a sink that falls behind loses the oldest events, is told how many, and never slows the recorder.
 */
class OffLoopTraceSinkTests {
    private fun event(n: Int) = TraceEvent.Error(n.toLong().nanoseconds, "test.Event", "event-$n")

    @Test
    fun eventsReachTheSinkInOrderOnAnotherThreadAndFlushWaitsForThem() =
        recordedBlocking {
            val seen = Collections.synchronizedList(mutableListOf<String>())
            val threads = Collections.synchronizedSet(mutableSetOf<Thread>())
            val sink =
                OffLoopTraceSink(
                    TraceSink { e ->
                        threads.add(Thread.currentThread())
                        seen.add((e as TraceEvent.Error).message)
                    },
                    TraceDeliveryQueue(Dispatchers.IO),
                )
            repeat(5_000) { sink.emit(event(it)) }
            assertTrue(sink.flush(10.seconds), "flush must see every queued event delivered")
            assertEquals(List(5_000) { "event-$it" }, seen)
            assertTrue(Thread.currentThread() !in threads, "the sink ran on the recording thread")
            assertEquals(0, sink.dropped)
        }

    @Test
    fun aSinkThatFallsBehindLosesTheOldestIsToldHowManyAndNeverBlocksTheRecorder() =
        recordedBlocking {
            val release = CountDownLatch(1)
            val entered = CountDownLatch(1)
            val seen = Collections.synchronizedList(mutableListOf<TraceEvent>())
            val sink =
                OffLoopTraceSink(
                    TraceSink { e ->
                        entered.countDown()
                        release.await()
                        seen.add(e)
                    },
                    TraceDeliveryQueue(Dispatchers.IO, capacity = CAPACITY),
                )
            sink.emit(event(0))
            assertTrue(entered.await(5, TimeUnit.SECONDS), "the first event never reached the sink")
            // The sink is now blocked holding event 0. Every emit must still return at once.
            // The sink is let go only after the emits returned, so an emit that waited for it never returns: the guard fails that.
            try {
                hangGuarded(
                    "$TOTAL emits behind a blocked sink: emit must never wait for the sink",
                ) { for (n in 1..TOTAL) sink.emit(event(n)) }
            } finally {
                release.countDown()
            }
            assertTrue(sink.flush(10.seconds))

            // Event 0, then one overflow report, then the newest CAPACITY events, oldest first.
            val messages = seen.map { (it as? TraceEvent.Error)?.message }
            assertEquals("event-0", messages.first())
            val report = assertIs<TraceEvent.Drop>(seen[1])
            assertEquals(OffLoopTraceSink.OVERFLOW_TYPE, report.type)
            val expectedDropped = TOTAL - CAPACITY
            assertEquals(expectedDropped.toLong(), sink.dropped)
            assertTrue(report.message.startsWith("$expectedDropped "), "the report must say how many: ${report.message}")
            assertEquals(((TOTAL - CAPACITY + 1)..TOTAL).map { "event-$it" }, messages.drop(2))
        }

    @Test
    fun twoCapturesSharingOneSinkInterleaveInTheOrderTheyRecorded() =
        recordedBlocking {
            val seen = Collections.synchronizedList(mutableListOf<String>())
            val shared = TraceSink { e -> seen.add((e as TraceEvent.Error).message) }
            val queue = TraceDeliveryQueue(Dispatchers.IO)
            // A server's own capture and one of its connections' captures, both onto the same sink.
            val serverLevel = OffLoopTraceSink(shared, queue)
            val connection = OffLoopTraceSink(shared, queue)
            repeat(1_000) { n -> (if (n % 2 == 0) serverLevel else connection).emit(event(n)) }
            assertTrue(serverLevel.flush(10.seconds))
            assertEquals(List(1_000) { "event-$it" }, seen)
        }

    @Test
    fun aSinkThatThrowsACancellationLosesOnlyThatEvent() =
        recordedBlocking {
            val seen = Collections.synchronizedList(mutableListOf<String>())
            val sink =
                OffLoopTraceSink(
                    TraceSink { e ->
                        val m = (e as TraceEvent.Error).message
                        if (m == "event-1") throw CancellationException("the sink's own")
                        seen.add(m)
                    },
                    TraceDeliveryQueue(Dispatchers.IO),
                )
            repeat(3) { sink.emit(event(it)) }
            assertTrue(sink.flush(5.seconds), "nobody delivers any more")
            assertEquals(listOf("event-0", "event-2"), seen)
        }

    @Test
    fun aSinkThatThrowsLosesOnlyThatEvent() =
        recordedBlocking {
            val seen = Collections.synchronizedList(mutableListOf<String>())
            val sink =
                OffLoopTraceSink(
                    TraceSink { e ->
                        val m = (e as TraceEvent.Error).message
                        if (m == "event-1") error("a broken sink")
                        seen.add(m)
                    },
                    TraceDeliveryQueue(Dispatchers.IO),
                )
            repeat(3) { sink.emit(event(it)) }
            assertTrue(sink.flush(5.seconds))
            assertEquals(listOf("event-0", "event-2"), seen)
        }

    @Test
    fun flushGivesUpOnAStuckSinkWithinItsBound() =
        recordedBlocking {
            val release = CountDownLatch(1)
            val sink = OffLoopTraceSink(TraceSink { release.await() }, TraceDeliveryQueue(Dispatchers.IO))
            sink.emit(event(0))
            sink.emit(event(1))
            // The sink is let go only after the flush returned, so a flush that waited for it past its bound never returns.
            val done =
                try {
                    hangGuarded("flush waited on a stuck sink past its bound") { sink.flush(100.milliseconds) }
                } finally {
                    release.countDown()
                }
            assertEquals(false, done)
        }

    /** Runs [body] on another thread and fails by [what] if it does not return: a hang guard, nothing reads how long it took. */
    private suspend fun <T : Any> hangGuarded(
        what: String,
        body: suspend () -> T,
    ): T {
        val running = CoroutineScope(Dispatchers.IO).async { body() }
        return withTimeoutOrNull(HANG_GUARD) { running.await() } ?: throw AssertionError("never returned: $what")
    }

    private companion object {
        val HANG_GUARD = 60.seconds
        const val CAPACITY = 64
        const val TOTAL = 20_000
    }
}

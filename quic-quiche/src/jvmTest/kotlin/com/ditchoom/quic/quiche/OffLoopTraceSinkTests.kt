package com.ditchoom.quic.quiche

import com.ditchoom.io.Clocks
import com.ditchoom.quic.quiche.core.testing.nativeBytes
import com.ditchoom.quic.quiche.trace.LateTraceSink
import com.ditchoom.quic.quiche.trace.Losses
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
                    TraceDeliveryQueue(Dispatchers.IO, Clocks.System, nativeBytes(MEMORY)),
                )
            repeat(5_000) { sink.emit(event(it)) }
            assertTrue(sink.flush(10.seconds), "flush must see every queued event delivered")
            assertEquals(List(5_000) { "event-$it" }, seen)
            assertTrue(Thread.currentThread() !in threads, "the sink ran on the recording thread")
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
                    TraceDeliveryQueue(Dispatchers.IO, Clocks.System, nativeBytes(MEMORY), CAPACITY),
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

            // Every event is there or counted, where it is missing, and the newest are all there.
            var next = 0
            var missing = 0L
            for (e in seen) {
                when (e) {
                    is TraceEvent.Drop -> {
                        assertEquals(Losses.OVERFLOW_TYPE, e.type)
                        missing += e.message.substringBefore(' ').toLong()
                    }
                    else -> {
                        val n = e.at.inWholeNanoseconds.toInt()
                        assertEquals(missing, (n - next).toLong(), "what the reports before event $n count")
                        missing = 0
                        next = n + 1
                    }
                }
            }
            assertEquals(TOTAL + 1, next, "the newest event is there")
            assertEquals(0L, missing)
            assertTrue(seen.any { it is TraceEvent.Drop }, "far more than $CAPACITY waited")
        }

    @Test
    fun twoCapturesSharingOneSinkInterleaveInTheOrderTheyRecorded() =
        recordedBlocking {
            val seen = Collections.synchronizedList(mutableListOf<String>())
            val shared = TraceSink { e -> seen.add((e as TraceEvent.Error).message) }
            val queue = TraceDeliveryQueue(Dispatchers.IO, Clocks.System, nativeBytes(MEMORY))
            // A server's own capture and one of its connections' captures, both onto the same sink.
            val serverLevel = OffLoopTraceSink(shared, queue)
            val connection = OffLoopTraceSink(shared, queue)
            repeat(1_000) { n -> (if (n % 2 == 0) serverLevel else connection).emit(event(n)) }
            assertTrue(serverLevel.flush(10.seconds))
            assertEquals(List(1_000) { "event-$it" }, seen)
        }

    /** Whatever a sink throws, a cancellation too, is its own: it loses that event, and is told so before the next one or at the end. */
    @Test
    fun anEventTheSinkThrewBackIsLostAloneAndToldOf() =
        recordedBlocking {
            for (thrown in listOf(IllegalStateException("a broken sink"), CancellationException("the sink's own"))) {
                val seen = Collections.synchronizedList(mutableListOf<TraceEvent>())
                val sink =
                    OffLoopTraceSink(
                        TraceSink { e ->
                            if (e == event(1) || e == event(3)) throw thrown
                            seen.add(e)
                        },
                        TraceDeliveryQueue(Dispatchers.IO, Clocks.System, nativeBytes(MEMORY)),
                    )
                repeat(4) { sink.emit(event(it)) }
                assertTrue(sink.flush(HANG_GUARD), "nobody delivers any more")
                assertEquals(listOf(0, 1, 2, 3).map { it.nanoseconds }, seen.map { it.at }, "$seen")
                for (lost in listOf(seen[1], seen[3])) assertTrue(assertIs<TraceEvent.Drop>(lost).message.startsWith("1 "), "$seen")
            }
        }

    /** A sink called in place, and a server's whose factory was late: nothing need follow the event that was thrown back. */
    @Test
    fun aSinkCalledInPlaceIsToldOfItsLastEventThoughNoneFollows() {
        val seen = mutableListOf<TraceEvent>()
        val sink =
            LateTraceSink.to { e ->
                if (e == event(1)) error("a broken sink")
                seen.add(e)
            }
        repeat(2) { sink.emit(event(it)) }
        assertEquals(event(0), seen[0])
        assertTrue(assertIs<TraceEvent.Drop>(seen[1]).message.startsWith("1 "))
    }

    /** The word itself is thrown back too: its count goes with the next one, and nobody waits for a sink that takes nothing. */
    @Test
    fun aSinkThatTakesNothingForAWhileHearsOfAllItMissedOnceItDoes() =
        recordedBlocking {
            val seen = Collections.synchronizedList(mutableListOf<TraceEvent>())
            val sink =
                OffLoopTraceSink(
                    TraceSink { e ->
                        if (e.at < 3.nanoseconds) error("a broken sink")
                        seen.add(e)
                    },
                    TraceDeliveryQueue(Dispatchers.IO, Clocks.System, nativeBytes(MEMORY)),
                )
            repeat(3) { sink.emit(event(it)) }
            assertTrue(sink.flush(HANG_GUARD))
            repeat(2) { sink.emit(event(3 + it)) }
            assertTrue(sink.flush(HANG_GUARD))
            assertEquals(listOf<TraceEvent>(event(3), event(4)), seen.filterIsInstance<TraceEvent.Error>())
        }

    @Test
    fun flushGivesUpOnAStuckSinkWithinItsBound() =
        recordedBlocking {
            val release = CountDownLatch(1)
            val sink =
                OffLoopTraceSink(TraceSink { release.await() }, TraceDeliveryQueue(Dispatchers.IO, Clocks.System, nativeBytes(MEMORY)))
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
        const val MEMORY = 1024 * 1024
        const val CAPACITY = 64
        const val TOTAL = 20_000
    }
}

@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.quic.quiche.trace

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.io.Clocks
import com.ditchoom.quic.QuicOptions
import com.ditchoom.quic.QuicRefusal
import com.ditchoom.quic.Tracing
import com.ditchoom.quic.quiche.PathKey
import com.ditchoom.quic.quiche.Quiche
import com.ditchoom.quic.quiche.core.conn.Qlog
import com.ditchoom.quic.quiche.core.conn.QlogWay
import com.ditchoom.quic.quiche.core.edge.TrackedFactory
import com.ditchoom.quic.quiche.core.testing.HandClock
import com.ditchoom.quic.quiche.core.testing.nativeBytes
import com.ditchoom.quic.quiche.core.udp.MadeMemory
import com.ditchoom.quic.quiche.core.udp.nativeBytes
import com.ditchoom.quic.quiche.traceRecorderFor
import com.ditchoom.quic.trace.QuicTraceCapture
import com.ditchoom.quic.trace.RecordingWrites
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.trace.TraceDirection
import com.ditchoom.trace.TraceEvent
import com.ditchoom.trace.TraceSink
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import java.io.File
import java.util.Collections
import java.util.concurrent.CountDownLatch
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.coroutines.CoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.nanoseconds
import kotlin.time.Duration.Companion.seconds

/**
 * The memory a recording waits in is the recording's own: made with its first connection, shared by every capture that says the same,
 * freed after the last; and what is lost of it, or still in it as the process ends, is told.
 */
class CaptureMemoryTests {
    private val peer = PathKey(4, 1, 0L, 1L)

    private fun event(n: Int) = TraceEvent.Error(n.toLong().nanoseconds, "test.Event", "event-$n")

    private fun part(
        writes: RecordingWrites,
        clocks: Clocks = Clocks.System,
    ): TraceMemory = assertIs<TraceMemory.Made.Ok<TraceMemory>>(TraceMemory.of(writes, clocks)).value

    /** Runs what the delivery does on the test's thread, when the test says so. */
    private class Held : CoroutineDispatcher() {
        private val waiting = ArrayDeque<Runnable>()

        override fun dispatch(
            context: CoroutineContext,
            block: Runnable,
        ) {
            waiting += block
        }

        fun run() {
            while (true) (waiting.removeFirstOrNull() ?: return).run()
        }
    }

    @Test
    fun capturesThatSayTheSameShareOneMemoryOfTheSizeTheyAskForGivenBackWithTheLast(): Unit =
        recordedBlocking {
            val factory = TrackedFactory()
            // As a capture built inside each connect is: a value of its own every time.
            val writes = { QuicTraceCapture.perConnection { TraceSink { } }.withWrites(memoryOfItsOwn(factory, 256.bytes * 1024)).writes }
            val first = part(writes())
            val parts = List(8) { part(writes()) }
            assertEquals(1, factory.live(), "nine captures of one size and factory")
            assertEquals(256 * 1024 / 128, TraceDeliveryQueue.entriesFor(256 * 1024))
            first.letGo()
            first.letGo()
            parts.drop(1).forEach { it.letGo() }
            assertIs<TraceMemory.Another.One>(parts[0].another()).memory.letGo()
            assertEquals(1, factory.live(), "a part let go of twice counts once: one still records")
            parts[0].letGo()
            withTimeout(HANG_GUARD) { Quiche.awaitMemoryBack(writes() as RecordingWrites.Gathered) }
            assertEquals(0, factory.live(), "the memory went back to its factory")
        }

    /** Connections that come and go while a sink is stuck take no second memory. */
    @Test
    fun aMemoryAStuckSinkStillHoldsIsTakenUpAgainByTheNextConnection(): Unit =
        recordedBlocking {
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            val factory = TrackedFactory()
            val writes = memoryOfItsOwn(factory)
            val stuck = part(writes)
            stuck
                .sinkFor {
                    entered.countDown()
                    release.await()
                }.emit(event(0))
            entered.await()
            stuck.letGo()
            try {
                repeat(5) { part(writes).letGo() }
                assertEquals(1, factory.live())
            } finally {
                release.countDown()
            }
            withTimeout(HANG_GUARD) { Quiche.awaitMemoryBack(writes) }
            assertEquals(0, factory.live())
        }

    @Test
    fun aStuckSinkTakesNoRoomFromAMemoryOfAnotherFactory(): Unit =
        recordedBlocking {
            val release = CountDownLatch(1)
            val stuck = part(memoryOfItsOwn())
            val seen = Collections.synchronizedList(mutableListOf<TraceEvent>())
            val free = part(memoryOfItsOwn())
            try {
                val stuckSink = stuck.sinkFor { release.await() }
                val freeSink = free.sinkFor { seen.add(it) }
                freeSink.emit(event(0))
                repeat(5_000) { stuckSink.emit(event(it)) }
                freeSink.emit(event(1))
                assertTrue(freeSink.flush(HANG_GUARD))
                assertEquals(listOf<TraceEvent>(event(0), event(1)), seen)
            } finally {
                release.countDown()
                stuck.letGo()
                free.letGo()
            }
        }

    @Test
    fun aFactoryThatHasNoMemoryForTheCaptureIsATypedRefusalAndLeavesNothing() {
        val planted = IllegalStateException("no memory")
        val refusing =
            object : BufferFactory by BufferPool.io {
                override fun allocate(
                    size: ByteCount,
                    byteOrder: ByteOrder,
                ): PlatformBuffer = throw planted
            }
        val writes = memoryOfItsOwn(refusing)
        val options = QuicOptions.Default.withTrace(Tracing.Captured(QuicTraceCapture.sharing { }.withWrites(writes)))
        val refused = assertIs<TraceMemory.Made.Refused>(traceRecorderFor(options, Clocks.System))
        assertEquals(QuicRefusal.CaptureMemory(writes.memory, QuicRefusal.CaptureMemory.Why.FactoryThrew(planted)), refused.refusal)
        assertEquals(0, live(writes))
    }

    @Test
    fun aFactoryOfMemoryWithoutAnAddressIsRefusedAsThat() {
        val refused = assertIs<TraceMemory.Made.Refused>(TraceMemory.of(memoryOfItsOwn(BufferFactory.managed()), Clocks.System))
        assertEquals<QuicRefusal.CaptureMemory.Why>(QuicRefusal.CaptureMemory.Why.NotNative, refused.refusal.why)
    }

    /** The application's buffer throws as it is freed: the recording is over all the same, and whoever waits for that is told. */
    @Test
    fun aMemoryThatThrowsAsItIsFreedIsOverAllTheSame() {
        val held = Held()
        val over = ArrayList<TraceDeliveryQueue>()
        val factory = TrackedFactory().also { it.onFree = { error("the application's memory") } }
        val memory = assertIs<MadeMemory.Made>(factory.nativeBytes(MEMORY)).bytes
        val queue = TraceDeliveryQueue(held, HandClock().clocks(), memory, over = { over += it })
        queue.letGo()
        held.run()
        assertEquals(0, factory.live(), "it was freed")
        assertEquals(listOf(queue), over)
        assertTrue(!queue.hold(), "nobody records in it any more")
    }

    /** A sink and a disk that are both stuck cost a close one limit, not one each. */
    @Test
    fun aCloseWaitsOneLimitForItsSinkAndItsQlog(): Unit =
        recordedBlocking {
            val go = CountDownLatch(1)
            val clock = HandClock()
            val memory = part(memoryOfItsOwn(), clock.clocks())
            val recorder = QuicTraceRecorder(memory.sinkFor { go.await() }, Clocks.System.marks.markNow())
            recorder.record(event(0))
            LiveTraces.qlogStarted()
            val end =
                async(Dispatchers.IO) {
                    LiveTraces.handOn(
                        TraceCapture.On(recorder, memory = memory),
                        Qlog.File(QlogWay.Gathered),
                        SharedSync { go.await() },
                        clock.clocks(),
                    )
                }
            try {
                withTimeout(HANG_GUARD) {
                    val time =
                        launch {
                            while (true) {
                                clock.awaitAnySleeping()
                                clock.advance(RecorderSink.FLUSH_BOUND)
                            }
                        }
                    end.await()
                    time.cancel()
                }
            } finally {
                go.countDown()
                memory.letGo()
            }
        }

    @Test
    fun aCaptureWrittenThroughHoldsNoMemoryAndIsInItsSinkBeforeTheRecorderGoesOn() {
        val heard = mutableListOf<Pair<Thread, TraceEvent>>()
        part(RecordingWrites.Through).sinkFor { heard += Thread.currentThread() to it }.emit(event(1))
        assertEquals(listOf<Pair<Thread, TraceEvent>>(Thread.currentThread() to event(1)), heard)
    }

    @Test
    fun aSinkWhoseEventsWereAllEvictedIsToldAlthoughItNeverRecordsAgain(): Unit =
        recordedBlocking {
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            val queue = TraceDeliveryQueue(Dispatchers.IO, Clocks.System, nativeBytes(MEMORY), capacity = 4)
            val busy =
                OffLoopTraceSink({
                    entered.countDown()
                    release.await()
                }, queue)
            val quiet = Collections.synchronizedList(mutableListOf<TraceEvent>())
            val ended = OffLoopTraceSink({ quiet.add(it) }, queue)
            busy.emit(event(0))
            entered.await()
            repeat(2) { ended.emit(event(10 + it)) }
            repeat(8) { busy.emit(event(20 + it)) }
            release.countDown()
            assertTrue(ended.flush(HANG_GUARD))
            val told = assertIs<TraceEvent.Drop>(quiet.single(), "the connection that ended hears of its loss")
            assertEquals(Losses.OVERFLOW_TYPE, told.type)
            assertEquals(11.nanoseconds, told.at, "at the time of the last event lost")
            assertTrue(told.message.startsWith("2 "), told.message)
        }

    /** The event of [quiet] is evicted while another sink is being called: gone from the queue, and not told of yet. */
    @Test
    fun aFlushReturnsOnlyOnceTheLossIsTold() {
        val held = Held()
        val queue = TraceDeliveryQueue(held, HandClock().clocks(), nativeBytes(MEMORY), capacity = 4)
        val heard = ArrayList<TraceEvent>()
        val quiet = OffLoopTraceSink({ heard += it }, queue)
        val heardAtTheFlush = ArrayList<Int>()
        val loud = OffLoopTraceSink({ }, queue)
        val first =
            OffLoopTraceSink({
                quiet.emit(event(1))
                CoroutineScope(Dispatchers.Unconfined).launch(start = CoroutineStart.UNDISPATCHED) {
                    quiet.flush(HANG_GUARD)
                    heardAtTheFlush += heard.size
                }
                repeat(4) { loud.emit(event(10 + it)) }
            }, queue)
        first.emit(event(0))
        repeat(4) { loud.emit(event(it)) }
        held.run()
        assertEquals(listOf(1), heardAtTheFlush)
    }

    /** One loop evicts what another recorded later: the word of it comes before the next event, and says no later time than that. */
    @Test
    fun theWordOfALossIsNeverLaterThanTheEventItComesBefore() {
        val losses = Losses()
        val heard = ArrayList<TraceEvent>()
        assertTrue(losses.add(9))
        assertTrue(!losses.add(7), "the sink is owed a word already")
        losses.handOn({ heard += it }, event(5))
        assertEquals(listOf(5, 5).map { it.nanoseconds }, heard.map { it.at })
        assertTrue(!losses.any)
    }

    /** Far more sinks than the queue has entries lose an event each: every one hears of it, and no flush waits for its limit. */
    @Test
    fun everySinkThatLostAnEventIsToldHoweverManyThereAre() {
        val held = Held()
        val queue = TraceDeliveryQueue(held, HandClock().clocks(), nativeBytes(MEMORY), capacity = 4)
        val heard = List(100) { ArrayList<TraceEvent>() }
        val sinks = heard.map { mine -> OffLoopTraceSink({ mine += it }, queue) }
        sinks.forEachIndexed { n, sink -> sink.emit(event(n)) }
        var back = 0
        for (sink in sinks) {
            CoroutineScope(Dispatchers.Unconfined).launch(start = CoroutineStart.UNDISPATCHED) { if (sink.flush(HANG_GUARD)) back++ }
        }
        held.run()
        assertEquals(List(100) { 1 }, heard.map { it.size }, "one word or one event each")
        assertEquals(96, heard.count { it.single() is TraceEvent.Drop })
        assertEquals(100, back, "closes that came back though the clock never moved")
    }

    /** What a recorder says goes to the queue it was made with: a memory made anew for its connection would be one nobody writes to. */
    @Test
    fun aCaptureWhoseMemoryWentBackIsOverAndMakesNoOther(): Unit =
        recordedBlocking {
            val factory = TrackedFactory()
            val writes = memoryOfItsOwn(factory)
            val memory = part(writes)
            val capture = TraceCapture.On(QuicTraceRecorder(memory.sinkFor { }, Clocks.System.marks.markNow()), memory = memory)
            capture.letGo()
            withTimeout(HANG_GUARD) { Quiche.awaitMemoryBack(writes) }
            assertIs<TraceCapture.Off>(capture.another())
            assertEquals(0, live(writes))
            assertEquals(0, factory.live())
        }

    /** The oldest event is the first line of a recording and says what the others hold: without it the sink hears first that it is gone. */
    @Test
    fun aRecordingWhoseFirstEventWasLostBeginsWithTheWordOfIt() {
        val held = Held()
        val queue = TraceDeliveryQueue(held, HandClock().clocks(), nativeBytes(MEMORY), capacity = 4)
        val heard = ArrayList<TraceEvent>()
        val sink = OffLoopTraceSink({ heard += it }, queue)
        repeat(5) { sink.emit(event(it)) }
        held.run()
        assertEquals(Losses.OVERFLOW_TYPE, assertIs<TraceEvent.Drop>(heard.first()).type)
        assertEquals((1..4).map { event(it) }, heard.drop(1))
    }

    /** A server's connection records before its factory answered: what waits is bounded, and the sink that comes hears first what is gone. */
    @Test
    fun aSinkThatComesLateHearsFirstWhatDidNotWaitForIt() {
        val held = Held()
        val queue = TraceDeliveryQueue(held, HandClock().clocks(), nativeBytes(MEMORY))
        val heard = ArrayList<TraceEvent>()
        val late = OffLoopTraceSink(queue)
        val recorded = LateTraceSink.DEFAULT_HELD + 10
        repeat(recorded) { late.emit(event(it)) }
        held.run()
        late.bind { heard += it }
        held.run()
        assertTrue(assertIs<TraceEvent.Drop>(heard.first()).message.startsWith("10 "))
        assertEquals((10 until recorded).map { event(it) }, heard.drop(1))
    }

    /** The factory hands every connection one sink: one coroutine calls it, whoever came first. */
    @Test
    fun connectionsWhoseFactoryAnswersWithOneSinkShareItsLane() {
        val held = Held()
        val queue = TraceDeliveryQueue(held, HandClock().clocks(), nativeBytes(MEMORY))
        val heard = ArrayList<TraceEvent>()
        val shared = TraceSink { heard += it }
        val first = OffLoopTraceSink(shared, queue)
        val late = OffLoopTraceSink(queue)
        late.emit(event(0))
        first.emit(event(1))
        late.bind(shared)
        late.emit(event(2))
        first.emit(event(3))
        held.run()
        assertEquals(listOf(0, 1, 2, 3).map { event(it) }.toSet(), heard.toSet())
        assertEquals(4, heard.size)
        assertSame(assertIs<Seat.At>(first.seat.load()).lane, assertIs<Seat.At>(late.seat.load()).lane)
    }

    @Test
    fun aFactoryThatThrewLeavesNothingWaiting() {
        val held = Held()
        val over = ArrayList<TraceDeliveryQueue>()
        val queue = TraceDeliveryQueue(held, HandClock().clocks(), nativeBytes(MEMORY), over = { over += it })
        val late = OffLoopTraceSink(queue)
        late.emit(event(0))
        held.run()
        queue.letGo()
        assertEquals(emptyList<TraceDeliveryQueue>(), over, "its event still waits for the factory")
        late.refuse()
        late.emit(event(1))
        held.run()
        assertEquals(listOf(queue), over)
    }

    /** However many sinks are stuck, the process waits once: the clock is moved by that one wait and by nothing more. */
    @Test
    fun theEndOfTheProcessWaitsOnceForAll(): Unit =
        recordedBlocking {
            val go = CountDownLatch(1)
            val entered = CountDownLatch(3)
            val parts =
                List(3) {
                    part(memoryOfItsOwn()).also { part ->
                        part
                            .sinkFor {
                                entered.countDown()
                                go.await()
                            }.emit(event(0))
                    }
                }
            entered.await()
            val clock = HandClock()
            val end = CoroutineScope(Dispatchers.IO).async { LiveTraces.handOnAll(clock.clocks()) }
            try {
                withTimeout(HANG_GUARD) { clock.awaitSleeping(1) }
                clock.advance(LiveTraces.LAST_WAIT)
                withTimeout(HANG_GUARD) { end.await() }
                assertEquals(0, clock.sleeping())
            } finally {
                go.countDown()
                parts.forEach { it.letGo() }
            }
        }

    /** The clock never moves, so nothing but being half full wakes the delivery: a burst is on its way out before its bytes are written over. */
    @Test
    fun theDeliveryIsWokenOnceHalfTheMemoryIsTaken(): Unit =
        recordedBlocking {
            val clock = HandClock()
            val arrived = CompletableDeferred<TraceEvent>()
            val first = CompletableDeferred<Unit>()
            val queue = TraceDeliveryQueue(Dispatchers.IO, clock.clocks(), nativeBytes(MEMORY))
            val sink = OffLoopTraceSink({ if (it is TraceEvent.DgramOut) arrived.complete(it) else first.complete(Unit) }, queue)
            sink.emit(event(0))
            withTimeout(HANG_GUARD) { first.await() }
            withTimeout(HANG_GUARD) { clock.awaitSleeping(1) }
            val datagrams = sink.datagrams(peer)
            val bytes = nativeBytes(DATAGRAM)
            repeat(MEMORY / 2 / DATAGRAM - 1) { datagrams.datagram(TraceDirection.Out, it.toLong(), bytes, 0, DATAGRAM) }
            assertEquals(1, clock.sleeping(), "less than half: it waits on")
            assertTrue(!arrived.isCompleted, "less than half: it waits on")
            datagrams.datagram(TraceDirection.Out, 1L, bytes, 0, DATAGRAM)
            withTimeout(HANG_GUARD) { arrived.await() }
        }

    /** The child ends its main with thousands of events still queued; every one is on its output, in order. */
    @Test
    fun aProcessThatEndsHandsOnWhatItRecorded() {
        val java = File(System.getProperty("java.home"), "bin/java").path
        val child =
            ProcessBuilder(java, "-cp", System.getProperty("java.class.path"), RecordingChild::class.java.name)
                .redirectError(ProcessBuilder.Redirect.DISCARD)
                .start()
        val lines = child.inputStream.bufferedReader().readLines()
        assertEquals(0, child.waitFor())
        assertEquals(RecordingChild.EVENTS, lines.size, "events that were queued as the process ended")
        assertEquals(List(RecordingChild.EVENTS) { "$it" }, lines)
    }

    private companion object {
        const val MEMORY = 1024 * 1024
        const val DATAGRAM = 1024
        val HANG_GUARD = 60.seconds
    }
}

/** The process of [CaptureMemoryTests.aProcessThatEndsHandsOnWhatItRecorded]: its sink cannot be done before its main returns. */
internal object RecordingChild {
    const val EVENTS = 5_000

    @JvmStatic
    fun main(args: Array<String>) {
        val mainReturns = CountDownLatch(1)
        val sink =
            TraceSink {
                mainReturns.await()
                println(it.at.inWholeNanoseconds)
            }
        val made = TraceMemory.of(RecordingWrites.Gathered.Default, Clocks.System) as TraceMemory.Made.Ok<TraceMemory>
        val off = made.value.sinkFor(sink)
        repeat(EVENTS) { off.emit(TraceEvent.TimerFired(it.toLong().nanoseconds)) }
        mainReturns.countDown()
    }
}

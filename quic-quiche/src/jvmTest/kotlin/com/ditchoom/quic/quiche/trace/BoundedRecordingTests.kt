@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.quic.quiche.trace

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.deterministic
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.io.Begins
import com.ditchoom.io.Clocks
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.QuicServerOptions
import com.ditchoom.quic.forServer
import com.ditchoom.quic.quiche.Quiche
import com.ditchoom.quic.quiche.core.conn.FlightArena
import com.ditchoom.quic.quiche.core.conn.Qlog
import com.ditchoom.quic.quiche.core.edge.ChainHome
import com.ditchoom.quic.quiche.core.edge.EdgeState
import com.ditchoom.quic.quiche.core.edge.EdgeWatch
import com.ditchoom.quic.quiche.core.edge.TicketHome
import com.ditchoom.quic.quiche.core.edge.acceptedTraceCapture
import com.ditchoom.quic.quiche.core.testing.HandClock
import com.ditchoom.quic.quiche.core.testing.nativeBytes
import com.ditchoom.quic.quiche.core.udp.MadeMemory
import com.ditchoom.quic.quiche.core.udp.nativeBytes
import com.ditchoom.quic.trace.QuicTraceCapture
import com.ditchoom.quic.trace.RecordingWrites
import com.ditchoom.sansio.testkit.conformance.HeldMemory
import com.ditchoom.sansio.testkit.conformance.assertBoundIsHeld
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.trace.TraceDirection
import com.ditchoom.trace.TraceEvent
import com.ditchoom.trace.TraceSink
import com.ditchoom.transport.ShutdownReport
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotSame
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.nanoseconds
import kotlin.time.Duration.Companion.seconds

/** What the application's code costs a recording is bounded: its threads, its memory, and the time others wait for it. */
class BoundedRecordingTests {
    private fun event(n: Int) = TraceEvent.Error(n.toLong().nanoseconds, "test.Event", "event-$n")

    private fun part(clocks: Clocks = Clocks.System): TraceMemory =
        (TraceMemory.of(memoryOfItsOwn(), clocks) as TraceMemory.Made.Ok<TraceMemory>).value

    /** Application code that holds each thread that runs it until [release], and counts them. */
    private class Holding(
        expected: Int,
    ) {
        private val inside = AtomicInteger()
        val most = AtomicInteger()
        val entered = CountDownLatch(expected)
        val release = CountDownLatch(1)

        fun hold() {
            most.accumulateAndGet(inside.incrementAndGet(), ::maxOf)
            entered.countDown()
            release.await()
            inside.decrementAndGet()
        }
    }

    /** The application's sink is called where events are recorded, and never by a close: it may block, or throw, or be busy with the close. */
    @Test
    fun aCloseNeverCallsASinkThatIsWrittenThrough(): Unit =
        recordedBlocking {
            var calls = 0
            val sink =
                LateTraceSink.to {
                    calls++
                    error("a sink that takes neither the event nor the word of its loss")
                }
            sink.emit(event(0))
            val before = calls
            sink.flush()
            assertEquals(before, calls, "calls of the sink")
        }

    /** The first caller goes on where it is woken, and blocks there: the next connection's close comes back all the same. */
    @Test
    fun aCallerOfCloseThatBlocksWhereItIsWokenHoldsUpNoOtherClose(): Unit =
        recordedBlocking {
            val holding = Holding(expected = 1)
            val memory = part()
            val capture = TraceCapture.On(QuicTraceRecorder(memory.sinkFor { }, Clocks.System.marks.markNow()), memory = memory)
            val edges = List(2) { edgeOf(capture) }
            CoroutineScope(Dispatchers.Unconfined).launch(start = CoroutineStart.UNDISPATCHED) {
                edges[0].freed.await(CloseCallers(1).placeOf(EmptyCoroutineContext))
                holding.hold()
            }
            try {
                edges[0].released(Qlog.None)
                holding.entered.await()
                edges[1].released(Qlog.None)
                withTimeout(HANG_GUARD) { edges[1].freed.await() }
            } finally {
                holding.release.countDown()
                capture.letGo()
            }
        }

    /** A peer opens connections, and so sinks: how many threads they start is not the peer's to say. */
    @Test
    fun stuckSinksTakeNoMoreThreadsThanTheirBound() {
        val holding = Holding(MOST_SINKS)
        val memory = part()
        try {
            repeat(4 * MOST_SINKS) { n ->
                memory
                    .sinkFor(
                        object : TraceSink {
                            override fun emit(event: TraceEvent) = holding.hold()
                        },
                    ).emit(event(n))
            }
            holding.entered.await()
        } finally {
            holding.release.countDown()
            memory.letGo()
        }
        assertTrue(holding.most.get() <= MOST_SINKS, "${holding.most.get()} threads called sinks at once")
    }

    @Test
    fun stuckTraceFactoriesTakeNoMoreThreadsThanTheirBound() {
        val holding = Holding(MOST_FACTORIES)
        val capture =
            QuicTraceCapture.perConnection {
                holding.hold()
                TraceSink { }
            }
        val options = QuicClientOptions.Default.withReplay(capture)
        val memory = part()
        val accepted = List(4 * MOST_FACTORIES) { acceptedTraceCapture(options.forServer(), Clocks.System.marks, memory) }
        try {
            holding.entered.await()
        } finally {
            holding.release.countDown()
            accepted.forEach { it.letGo() }
            memory.letGo()
        }
        assertTrue(holding.most.get() <= MOST_FACTORIES, "${holding.most.get()} threads ran factories at once")
    }

    /** Its connection is over and its factory never answers: the memory goes back once the limit of a close passed. */
    @Test
    fun aFactoryThatNeverAnswersKeepsNoMemory(): Unit =
        recordedBlocking {
            val clock = HandClock()
            val writes = memoryOfItsOwn()
            val memory = (TraceMemory.of(writes, clock.clocks()) as TraceMemory.Made.Ok<TraceMemory>).value
            memory.lateSink().emit(event(0))
            memory.letGo()
            val time =
                launch {
                    while (true) {
                        clock.awaitAnySleeping()
                        clock.advance(RecorderSink.FLUSH_BOUND)
                    }
                }
            withTimeout(HANG_GUARD) { Quiche.awaitMemoryBack(writes) }
            time.cancel()
        }

    /** The clock never moves: an end of the process that waited for the factory would not come. */
    @Test
    fun theEndOfTheProcessWaitsForNoFactory(): Unit =
        recordedBlocking {
            val memory = part()
            val late = memory.lateSink()
            try {
                late.emit(event(0))
                val end = async(Dispatchers.Default) { LiveTraces.handOnAll(HandClock().clocks()) }
                withTimeout(HANG_GUARD) { end.await() }
            } finally {
                late.refuse()
                memory.letGo()
            }
        }

    /** Runs what is given to it on the test's thread, when the test says so. */
    private class Held : CoroutineDispatcher() {
        private val waiting = ArrayDeque<Runnable>()

        override fun dispatch(
            context: CoroutineContext,
            block: Runnable,
        ) {
            waiting += block
        }

        /** Whether there was anything to run. */
        fun run(): Boolean = waiting.isNotEmpty().also { while (true) (waiting.removeFirstOrNull() ?: break).run() }
    }

    /** A dispatcher that never gets a thread, as an executor that is out of them. */
    private object NoThread : CoroutineDispatcher() {
        override fun dispatch(
            context: CoroutineContext,
            block: Runnable,
        ): Unit = throw OutOfMemoryError("unable to create native thread")
    }

    /** Neither the loop that accepts the connection nor the connection hears of it: it is untraced. */
    @Test
    fun aFactoryThatGetsNoThreadLeavesItsConnectionUntraced(): Unit =
        recordedBlocking {
            val writes = memoryOfItsOwn()
            val memory = (TraceMemory.of(writes, HandClock().clocks()) as TraceMemory.Made.Ok<TraceMemory>).value
            val options = QuicClientOptions.Default.withReplay(QuicTraceCapture.sharing { error("never asked") })
            val capture =
                acceptedTraceCapture(
                    options.forServer(),
                    Clocks.System.marks,
                    memory,
                    CallTurns(1, Begins.WhileActive, "factories", NoThread),
                )
            capture.record { it.record(event(0)) }
            capture.letGo()
            memory.letGo()
            // The clock never moves: nothing waits for a factory that was never asked.
            withTimeout(HANG_GUARD) { Quiche.awaitMemoryBack(writes) }
        }

    /** The sinks' dispatcher runs nothing, as if every thread of theirs were stuck; the sorting's runs when told. */
    private inner class Queue {
        val sorting = Held()
        val sinks = Held()
        val clock = HandClock()
        val queue =
            TraceDeliveryQueue(
                sorting,
                clock.clocks(),
                nativeBytes(MEMORY),
                ROOM,
                CallTurns(MOST_SINKS, Begins.Always, "sinks", sinks),
            )

        fun recorder(heard: MutableList<TraceEvent>) = OffLoopTraceSink(TraceSink { heard += it }, queue)

        fun record(
            to: OffLoopTraceSink,
            events: Int,
        ) = repeat(events) {
            to.emit(event(it))
            to.hurry()
            sorting.run()
        }

        /** The sinks get their threads, each lane in its turn. */
        fun letTheSinksRun() {
            while (sinks.run() || sorting.run()) Unit
        }

        fun aCloseGivesUp() = passes(RecorderSink.FLUSH_BOUND)

        fun passes(time: Duration) {
            sorting.run()
            clock.advance(time)
            sorting.run()
        }
    }

    private fun laneOf(recorder: OffLoopTraceSink): TraceLane = (recorder.seat.load() as Seat.At).lane

    private fun edgeOf(capture: TraceCapture) =
        EdgeState(
            BufferFactory.deterministic().allocate(ALPN.bytes),
            capture,
            TicketHome.NoneCome,
            ChainHome.NotKept,
            watch = EdgeWatch(Clocks.System.marks),
        )

    private fun lost(heard: List<TraceEvent>): Long =
        heard.filterIsInstance<TraceEvent.Drop>().sumOf { it.message.substringBefore(' ').toLong() }

    /** Two that are stuck take all the room; one that keeps within its share loses nothing for it, and each loses its own oldest. */
    @Test
    fun aSinkWithinItsShareLosesNothingToThoseThatAreStuck() {
        val queue = Queue()
        val heard = List(3) { ArrayList<TraceEvent>() }
        val (first, second, small) = heard.map(queue::recorder)
        queue.record(first, 2 * ROOM)
        queue.record(second, 2 * ROOM)
        queue.record(small, ROOM / 3)
        queue.letTheSinksRun()
        assertEquals<List<TraceEvent>>((0 until ROOM / 3).map(::event), heard[2])
        assertEquals(listOf(ROOM.toLong(), 2L * ROOM - ROOM / 2, 0L), heard.map(::lost))
        for (of in heard.take(2)) assertEquals(event(2 * ROOM - 1), of.last(), "the newest is there")
    }

    /** Their connections closed long ago: they keep some of their newest events, and most of the room is for the living. */
    @Test
    fun theLanesOfClosedConnectionsLeaveTheRoomToTheLiving() {
        val queue = Queue()
        val closed = List(100) { ArrayList<TraceEvent>() }
        for (heard in closed) {
            val recorder = queue.recorder(heard)
            queue.record(recorder, ROOM / 8)
            recorder.letGo()
            queue.aCloseGivesUp()
        }
        val heard = ArrayList<TraceEvent>()
        queue.record(queue.recorder(heard), ROOM / 2)
        queue.letTheSinksRun()
        assertEquals<List<TraceEvent>>((0 until ROOM / 2).map(::event), heard)
        // Sixteen keep four each, a quarter of the room in all; every sink is told exactly what it missed.
        assertEquals(List(84) { ROOM / 8L } + List(16) { ROOM / 8L - 4 }, closed.map(::lost))
        closed.takeLast(16).forEach { assertEquals(event(ROOM / 8 - 1), it.last()) }
    }

    /** Connections whose factories do not answer hold a quarter of the room together, and nothing once their close gave up waiting. */
    @Test
    fun whatWaitsForFactoriesIsBoundedAndToldOnceTheyAnswer() {
        val queue = Queue()
        val late = List(8) { OffLoopTraceSink(queue.queue) }
        late.forEach { queue.record(it, ROOM / 8) }
        late.first().letGo()
        queue.aCloseGivesUp()
        val heard = late.map { ArrayList<TraceEvent>() }
        late.forEachIndexed { n, recorder -> recorder.bind(TraceSink { heard[n] += it }) }
        queue.sorting.run()
        queue.letTheSinksRun()
        val all = ROOM / 8L
        val expected = listOf(all, 0L) + List(6) { all }
        assertEquals(expected, heard.map(::lost), "the closed one, the one that still had room, and those that had none")
        assertEquals<List<TraceEvent>>((0 until ROOM / 8).map(::event), heard[1])
    }

    /** The application's `equals` and `hashCode` say nothing of which object is called: one that changes is one sink, two that are equal are two. */
    @Test
    fun aSinkIsTheObjectItIs() {
        class Listed(
            val heard: MutableList<TraceEvent> = ArrayList(),
        ) : TraceSink {
            override fun emit(event: TraceEvent) {
                heard += event
            }

            override fun equals(other: Any?): Boolean = other is Listed && other.heard == heard

            override fun hashCode(): Int = heard.hashCode()
        }
        val queue = Queue()
        val (one, other) = List(2) { Listed() }
        val recorders = listOf(one, other, one).map { OffLoopTraceSink(it, queue.queue) }
        for (recorder in recorders) {
            queue.record(recorder, 1)
            queue.letTheSinksRun()
        }
        val (first, second, third) = recorders.map(::laneOf)
        assertSame(first, third)
        assertNotSame(first, second)
        assertEquals(listOf(2, 1), listOf(one.heard.size, other.heard.size))
    }

    /** The last close decides: what the sink has not taken counts from there, not from the close of a connection before it. */
    @Test
    fun aCloseThatGivesUpTakesNothingFromAConnectionThatUsedTheSinkSince() {
        val queue = Queue()
        val heard = ArrayList<TraceEvent>()
        val shared = TraceSink { heard += it }
        val first = OffLoopTraceSink(shared, queue.queue)
        queue.record(first, ROOM / 8)
        first.letGo()
        queue.passes(RecorderSink.FLUSH_BOUND - 1.seconds)
        val second = OffLoopTraceSink(shared, queue.queue)
        queue.record(second, ROOM / 8)
        second.letGo()
        queue.passes(1.seconds)
        assertEquals(ROOM / 4L, laneOf(second).waiting, "the first close gave up")
        queue.passes(RecorderSink.FLUSH_BOUND - 1.seconds)
        assertEquals(4L, laneOf(second).waiting, "the second did too")
    }

    /** Its factory answers after its close, with the sink of a connection that closed before it: its events wait as long as its own close. */
    @Test
    fun aSinkThatComesAfterTheCloseKeepsItsEventsAsLongAsThatCloseWaits() {
        val queue = Queue()
        val shared = TraceSink { }
        val first = OffLoopTraceSink(shared, queue.queue)
        queue.record(first, 1)
        first.letGo()
        queue.passes(1.seconds)
        val late = OffLoopTraceSink(queue.queue)
        queue.record(late, ROOM / 8)
        late.letGo()
        queue.passes(1.seconds)
        late.bind(shared)
        queue.passes(RecorderSink.FLUSH_BOUND - 2.seconds)
        assertEquals(ROOM / 8L + 1, laneOf(late).waiting, "the first close gave up")
        queue.passes(1.seconds)
        assertEquals(4L, laneOf(late).waiting, "the late one's did too")
    }

    /** Whoever comes when the last holder has let go is too late, though others keep the memory: the connection is over once. */
    @Test
    fun aCaptureIsNotTakenUpAgainOnceItsLastHolderLetGo() {
        val writes = memoryOfItsOwn()
        val (kept, over) = List(2) { (TraceMemory.of(writes, HandClock().clocks()) as TraceMemory.Made.Ok<TraceMemory>).value }
        try {
            over.sinkFor { }
            over.letGo()
            assertSame(TraceMemory.Another.Over, over.another())
        } finally {
            kept.letGo()
        }
    }

    /** Sixteen are stuck and the peer goes on connecting: the factories of connections that ended meanwhile are never asked. */
    @Test
    fun aFactoryIsNotAskedForAConnectionThatEndedBeforeItsTurn() {
        for (writes in listOf(memoryOfItsOwn(), RecordingWrites.Through)) {
            val holding = Holding(MOST_FACTORIES)
            val asked = AtomicInteger()
            val last = CountDownLatch(1)
            val options = { then: () -> Unit ->
                QuicClientOptions.Default.withReplay(QuicTraceCapture.perConnection { TraceSink { }.also { then() } })
            }
            val memory = (TraceMemory.of(writes, HandClock().clocks()) as TraceMemory.Made.Ok<TraceMemory>).value
            val stuck =
                options {
                    asked.incrementAndGet()
                    holding.hold()
                }
            val accepted = ArrayList<TraceCapture>()
            try {
                repeat(MOST_FACTORIES) { accepted += acceptedTraceCapture(stuck.forServer(), Clocks.System.marks, memory) }
                holding.entered.await()
                repeat(3 * MOST_FACTORIES) { acceptedTraceCapture(stuck.forServer(), Clocks.System.marks, memory).letGo() }
                // Asked in their order: once this one is, no other is still to come.
                accepted += acceptedTraceCapture(options { last.countDown() }.forServer(), Clocks.System.marks, memory)
            } finally {
                holding.release.countDown()
            }
            last.await()
            accepted.forEach { it.letGo() }
            memory.letGo()
            assertEquals(MOST_FACTORIES, asked.get(), "factories asked, $writes")
        }
    }

    /** The sinks' threads are all stuck and the peer goes on connecting: the sinks that wait are bounded, and who records next says how many went. */
    @Test
    fun theSinksOfClosedConnectionsAreBounded() {
        val queue = Queue()
        val called = HashSet<Int>()
        val closed = MOST_LEFT + GONE
        repeat(closed) { n ->
            val recorder = OffLoopTraceSink(TraceSink { called += n }, queue.queue)
            queue.record(recorder, 1)
            recorder.letGo()
            queue.aCloseGivesUp()
        }
        val heard = ArrayList<TraceEvent>()
        queue.record(queue.recorder(heard), 1)
        queue.letTheSinksRun()
        assertEquals((GONE until closed).toSet(), called, "the oldest went")
        val told = heard.filterIsInstance<TraceEvent.Drop>().single()
        assertTrue(told.message.startsWith("$GONE "), told.message)
        assertEquals(event(0), heard.last())
    }

    /** A thread that gets no turn on a busy machine holds up every garbage collection of the process, so none is made to wait behind others. */
    @Test
    fun aSinkIsCalledAtThePriorityItsThreadHas() {
        val queue = Queue()
        val own = Thread.currentThread().priority
        val priorities = ArrayList<Int>()
        queue.record(OffLoopTraceSink(TraceSink { priorities += Thread.currentThread().priority }, queue.queue), 1)
        queue.letTheSinksRun()
        assertEquals(listOf(own), priorities)
    }

    /** One factory has the only turn: the next connection's waits, and nothing of it is left once that ends. The first is asked though its own did. */
    @Test
    fun aFactoryThatWaitsForItsTurnLeavesNothingBehind() {
        val calls = Held()
        val asked = ArrayList<Int>()
        val factories = CallTurns(1, Begins.WhileActive, "factories", calls)
        val memory = part()
        val accepted =
            List(3) { n ->
                val sinks = QuicTraceCapture.perConnection { TraceSink { }.also { asked += n } }
                acceptedTraceCapture(
                    QuicServerOptions.Default.withReplay(sinks).forServer(),
                    Clocks.System.marks,
                    memory,
                    factories,
                )
            }
        accepted.take(2).forEach { it.letGo() }
        while (calls.run()) Unit
        accepted[2].letGo()
        memory.letGo()
        assertEquals(listOf(0, 2), asked)
    }

    /** It holds its thread and its lane: a connection that comes to it later must not call it a second time meanwhile. */
    @Test
    fun aSinkThatIsBeingCalledIsNotLetGoOf() {
        val queue = Queue()
        val heard = ArrayList<TraceEvent>()
        val others = AtomicInteger()
        var inside = 0
        val stuck =
            TraceSink { event ->
                assertEquals(0, inside++, "calls of one sink at once")
                if (heard.isEmpty()) {
                    repeat(MOST_LEFT + GONE) {
                        val other = OffLoopTraceSink(TraceSink { others.incrementAndGet() }, queue.queue)
                        queue.record(other, 1)
                        other.letGo()
                        queue.aCloseGivesUp()
                    }
                }
                heard += event
                inside--
            }
        val first = OffLoopTraceSink(stuck, queue.queue)
        queue.record(first, 2)
        first.letGo()
        queue.aCloseGivesUp()
        queue.sinks.run()
        val second = OffLoopTraceSink(stuck, queue.queue)
        queue.record(second, 1)
        queue.letTheSinksRun()
        assertSame(laneOf(first), laneOf(second))
        assertEquals(event(0), heard.first())
        assertEquals(1L, heard.filterIsInstance<TraceEvent.Drop>().filter { it.type == Losses.OVERFLOW_TYPE }.sumOf { lost(listOf(it)) })
    }

    /** The sorting hears of the close while the connection's last events are still in the ring behind another's: nothing of them is late. */
    @Test
    fun whatWasRecordedBeforeTheCloseIsNotTakenForLate() {
        val room = 16 * 1024
        val held = Held()
        val queue = TraceDeliveryQueue(held, HandClock().clocks(), nativeBytes(MEMORY), room)
        val other = OffLoopTraceSink(TraceSink { }, queue)
        val heard = ArrayList<TraceEvent>()
        val recorder = OffLoopTraceSink(TraceSink { heard += it }, queue)
        // Enough of the other's that the sorting looks at who asks before it comes to these.
        repeat(room / 2) { other.emit(event(it)) }
        val last = List(room / 4) { event(it) }
        last.forEach(recorder::emit)
        recorder.letGo()
        held.run()
        assertEquals<List<TraceEvent>>(last, heard)
    }

    /** What still comes once the close is long over is bounded as what was left then, also where nothing was. */
    @Test
    fun whatComesAfterTheCloseIsBounded() {
        val queue = Queue()
        val recorder = queue.recorder(ArrayList())
        queue.sorting.run()
        recorder.letGo()
        queue.aCloseGivesUp()
        queue.record(recorder, ROOM / 2)
        assertEquals(4L, laneOf(recorder).waiting)
    }

    /** Callers with no dispatcher that block where they are woken: a thread each, 64 at most, and the next is told at once. */
    @Test
    fun callersWithoutADispatcherTakeNoMoreThreadsThanTheirBound(): Unit =
        recordedBlocking {
            val holding = Holding(MOST_SINKS)
            val memory = part()
            val capture = TraceCapture.On(QuicTraceRecorder(memory.sinkFor { }, Clocks.System.marks.markNow()), memory = memory)
            val callers = CloseCallers(MOST_SINKS)
            val edges = List(4 * MOST_SINKS) { edgeOf(capture) }
            val beside = AtomicInteger()
            val all = CountDownLatch(edges.size - MOST_SINKS)
            val told = ArrayList<ShutdownReport>()
            for (edge in edges) {
                CoroutineScope(Dispatchers.Unconfined).launch(start = CoroutineStart.UNDISPATCHED) {
                    val report =
                        callers.closing { place ->
                            edge.freed.await(place)
                            if (place == CloserPlace.ItsOwn) beside.incrementAndGet().also { all.countDown() }
                            ShutdownReport.Clean.Confirmed
                        }
                    if (report == ShutdownReport.Clean.Confirmed) holding.hold() else told += report
                }
            }
            try {
                assertEquals(3 * MOST_SINKS, told.size, "told before their connections were over")
                assertTrue(
                    told.all {
                        it is ShutdownReport.Clean.HandedOver && it.connections == 1
                    },
                    "a report given before the close is over cannot be Confirmed: $told",
                )
                edges.forEach { it.released(Qlog.None) }
                holding.entered.await()
                // Their connections close all the same, and so does that of a caller with a dispatcher.
                all.await()
                assertEquals(3 * MOST_SINKS, beside.get())
                val own = edgeOf(capture)
                val report =
                    async(Dispatchers.Default) {
                        callers.closing {
                            own.freed.await(it)
                            ShutdownReport.Clean.Confirmed
                        }
                    }
                own.released(Qlog.None)
                withTimeout(HANG_GUARD) { assertEquals(ShutdownReport.Clean.Confirmed, report.await()) }
            } finally {
                holding.release.countDown()
                capture.letGo()
            }
            assertTrue(holding.most.get() <= MOST_SINKS, "${holding.most.get()} threads were held by callers of close")
        }

    /** Ten thousand close at once and are suspended: they go on on their own dispatcher, and not one thread is asked for. */
    @Test
    fun aCallerWithADispatcherTakesNoThread() {
        val own = Held()
        val callers = CloseCallers(1, NoThread)
        val freed = Freed()
        val back = AtomicInteger()
        repeat(MANY) {
            CoroutineScope(own).launch(start = CoroutineStart.UNDISPATCHED) {
                callers.closing { place ->
                    assertSame(CloserPlace.ItsOwn, place)
                    freed.await(place)
                    ShutdownReport.Clean.Confirmed
                }
                back.incrementAndGet()
            }
        }
        freed.complete()
        assertEquals(0, back.get(), "went on on the thread that said so")
        own.run()
        assertEquals(MANY, back.get())
    }

    /** One that is cancelled while it waits, or whose close throws, leaves its place to the next. */
    @Test
    fun aCallerThatLeavesGivesItsPlaceBack() {
        val callers = CloseCallers(1, Held())
        repeat(3) {
            val waiting =
                CoroutineScope(Dispatchers.Unconfined).launch {
                    callers.closing { place ->
                        assertTrue(place is CloserPlace.Given)
                        Freed().await(place)
                        ShutdownReport.Clean.Confirmed
                    }
                }
            assertSame(CloserPlace.NoneFree, callers.placeOf(EmptyCoroutineContext))
            waiting.cancel()
        }
        assertTrue(callers.placeOf(EmptyCoroutineContext) is CloserPlace.Given)
    }

    /** Every turn is taken: a lane that waits asks nobody for a thread, and is called once a turn is free. */
    @Test
    fun aLaneThatWaitsForItsTurnIsWokenByTheOneThatEnds() {
        val sorting = Held()
        val sinks = Held()
        val queue =
            TraceDeliveryQueue(sorting, HandClock().clocks(), nativeBytes(MEMORY), ROOM, CallTurns(1, Begins.Always, "sinks", sinks))
        val heard = List(3) { ArrayList<TraceEvent>() }
        heard.map { list -> OffLoopTraceSink(TraceSink { list += it }, queue) }.forEach { it.emit(event(0)) }
        sorting.run()
        assertEquals(listOf(0, 0, 0), heard.map { it.size })
        while (sinks.run() || sorting.run()) Unit
        assertEquals(List(3) { listOf<TraceEvent>(event(0)) }, heard)
    }

    /** What starts the lane has no turn for it, ever: it asks once for each event, and not again and again by itself. */
    @Test
    fun aLaneThatIsRefusedItsTurnDoesNotAskAgainByItself() {
        var asked = 0
        val memory = nativeBytes(MEMORY)
        val refuse = { turn: Turn ->
            asked++
            turn.neverCame()
        }
        val lane = TraceLane(TraceSink { }, FlightArena(memory), LaneTotals { }, refuse, refuse)
        val recorder = Queue().recorder(ArrayList())
        repeat(3) { lane.put(Sorted.Event(recorder, event(it))) }
        assertEquals(3, asked)
        assertEquals(3L, lane.waiting)
        memory.free()
    }

    /** Nobody asked the factory for the second connection, which ended before its turn: the next factory that is asked makes the trace that says so. */
    @Test
    fun aConnectionThatEndedBeforeItsFactoryWasAskedIsCounted() {
        for (writes in listOf(memoryOfItsOwn(), RecordingWrites.Through)) {
            val calls = Held()
            val factories = CallTurns(1, Begins.WhileActive, "factories", calls)
            val untraced = Untraced()
            val heard = List(3) { ArrayList<TraceEvent>() }
            val clock = HandClock()
            val memory = (TraceMemory.of(writes, clock.clocks()) as TraceMemory.Made.Ok<TraceMemory>).value
            var n = 0
            val sinks =
                QuicTraceCapture.perConnection {
                    val mine = heard[n++]
                    TraceSink { mine += it }
                }
            val options = QuicClientOptions.Default.withReplay(sinks)
            val accepted = List(3) { acceptedTraceCapture(options.forServer(), clock.clocks().marks, memory, factories, untraced) }
            accepted[1].letGo()
            while (calls.run()) Unit
            accepted[0].letGo()
            accepted[2].letGo()
            recordedBlocking { withTimeout(HANG_GUARD) { if (writes is RecordingWrites.Gathered) LiveTraces.handOnAll(clock.clocks()) } }
            memory.letGo()
            val word = heard[0].filterIsInstance<TraceEvent.Drop>().single()
            assertEquals(Untraced.TYPE to "1", word.type to word.message.substringBefore(' '), "$writes")
            assertEquals(listOf(0, 0), heard.drop(1).map { it.size }, "$writes: it is told once")
        }
    }

    /** Ten thousand echoes, both datagrams of each recorded, for a sink that is stuck: the memory asked for, and as many entries as fit it. */
    @Test
    fun aRecordingHoldsNoMoreThanItsMemory() {
        val held = HeldMemory(BufferPool.io)
        val writes = (RecordingWrites.Gathered.of(MEMORY.bytes, held) as RecordingWrites.Gathered.Made.Ok).writes
        val sorting = Held()
        val sinks = Held()
        assertBoundIsHeld("a QUIC recording", held, bound = MEMORY.bytes) {
            val made = writes.bufferFactory.nativeBytes(MEMORY) as MadeMemory.Made
            val queue = TraceDeliveryQueue(sorting, HandClock().clocks(), made.bytes, ROOM, CallTurns(1, Begins.Always, "sinks", sinks))
            var kept = 0
            val sink = OffLoopTraceSink(TraceSink { kept++ }, queue)
            val datagrams = sink.datagrams(PeerKey.v4(1, 1L))
            val bytes = nativeBytes(ECHO)
            repeat(ECHOES) {
                datagrams.datagram(TraceDirection.Out, it.toLong(), bytes, 0, ECHO)
                datagrams.datagram(TraceDirection.In, it.toLong(), bytes, 0, ECHO)
                sorting.run()
            }
            bytes.free()
            while (sinks.run() || sorting.run()) Unit
            // The heap's side: what waited for the sink, and the word of what is missing.
            assertTrue(kept <= ROOM + 2, "$kept entries were held")
            sink.letGo()
            queue.letGo()
            while (sinks.run() || sorting.run()) Unit
        }
        assertEquals(0.bytes, held.now, "the memory went back")
    }

    private companion object {
        const val MEMORY = 64 * 1024
        const val ROOM = 256
        const val ALPN = 32
        const val MOST_SINKS = 64
        const val MOST_FACTORIES = 16

        /** Lanes of closed connections: 16 with their newest events, the others only to be told of what they lost. */
        const val MOST_LEFT = 1_024
        const val GONE = 100
        const val MANY = 10_000
        const val ECHOES = 10_000
        const val ECHO = 40
        val HANG_GUARD = 30.seconds
    }
}

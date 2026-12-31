@file:OptIn(ExperimentalAtomicApi::class, InternalIoApi::class)

package com.ditchoom.quic.quiche.trace

import com.ditchoom.io.Begins
import com.ditchoom.io.Clocks
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.OwedWork
import com.ditchoom.io.WorkEnd
import com.ditchoom.io.startOwed
import com.ditchoom.io.within
import com.ditchoom.quic.quiche.core.conn.FlightArena
import com.ditchoom.quic.quiche.core.udp.NativeBytes
import com.ditchoom.trace.TraceDirection
import com.ditchoom.trace.TraceEvent
import com.ditchoom.trace.TraceSink
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.fetchAndUpdate
import kotlin.concurrent.atomics.update
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.nanoseconds

/**
 * The queue the [OffLoopTraceSink]s of one memory share. The connections' loops put what they record into a [TraceRing]; one coroutine, the
 * sorting, takes it from there and puts each event into the [TraceLane] of the application's sink it is for. The sorting calls nothing of the
 * application's, so no sink holds it up. It sorts at once what it finds when it starts, runs on while events keep coming, taking what
 * gathered every [LINGER] or when half the room is taken, and ends when none do.
 *
 * Past [capacity] events in all lanes together, a sink loses its own oldest, and only while more wait for it than its share, [capacity] by the
 * number of lanes where any wait. Within its share a stuck lane costs no other an event; but the share is smaller for each that is stuck, and the
 * sinks are called once a round is sorted, so of a burst that is more than its share in one round a sink that keeps up loses the oldest too. Lanes
 * that got stuck one after the other hold more than [capacity]: about twice as much for 4, 7.5 times for 1,000. The datagrams hold their bytes in [payloads]: one that later datagrams overwrote
 * before its turn reaches its sink as a [com.ditchoom.trace.TraceEvent.DgramOverwritten], with its time and length.
 *
 * [payloads] is held by whoever may still write a datagram: the maker first, others by [hold], each until it [letGo]s once. Once nobody
 * does and every sink heard what was for it, it is freed, and [over] is told. Events without a datagram may still come then.
 *
 * [sorts] must have a thread whatever the application does, as a view of `Dispatchers.IO` has. The sinks are called on [calls].
 */
internal class TraceDeliveryQueue(
    sorts: CoroutineDispatcher,
    private val clocks: Clocks,
    private val payloads: NativeBytes,
    private val capacity: Int = entriesFor(payloads.capacity),
    private val calls: CallTurns = CallTurns(64, Begins.Always, TRACE_THREAD, sorts),
    private val over: (TraceDeliveryQueue) -> Unit = {},
) {
    private val arena = FlightArena(payloads)
    private val ring = TraceRing(capacity, arena)
    private val memory = AtomicReference<Memory>(Memory.HeldBy(1))

    private sealed interface Memory {
        class HeldBy(
            val holders: Int,
        ) : Memory

        data object Freed : Memory

        fun with(more: Int): Memory = if (this is HeldBy) HeldBy(holders + more) else this
    }

    /** Entries that left the ring so far, each into its lane or lost and counted as that. */
    private val taken = AtomicLong(0)

    /** Someone who waits until the sorting is done with the entries up to [upTo], and with what it was asked before. */
    private class Waiter(
        val upTo: Long,
        val sorted: CompletableDeferred<Unit> = CompletableDeferred(),
    )

    /** The sorting's own: who waits, the first who came first. */
    private val waiters = ArrayDeque<Waiter>()

    private val totals = LaneTotals { rested -> if (rested.connections.load() == 0) ask { removeUnused(rested) } }

    /** The sorting's own: the lane of each sink that a connection records to, or that has something to hear. */
    private val lanes = HashMap<SinkItself, TraceLane>()

    /** The sorting's own: the lanes no connection uses, whose sinks did not take in time what waits for them, the latest last. */
    private val leftBehind = ArrayDeque<TraceLane>()

    /** The sorting's own: the sinks let go of so far, how many of them a trace has the word of, and the connections that are over. */
    private var gone = 0
    private var told = 0
    private var closes = 0L

    /** The sorting's own: the lanes to start once all have what was sorted, not at the first event of each. */
    private val begun = ArrayList<Turn>()

    /** The sorting's own: how many events wait for sinks that are not there yet. */
    private var held = 0

    /** What the sorting is asked to do beside its sorting, by any thread. */
    private val asked = Channel<() -> Unit>(Channel.UNLIMITED)
    private val hurried = Channel<Unit>(Channel.CONFLATED)

    /** Whether the sorting was told that half the room is taken and has not come since. */
    private val toldHalf = AtomicBoolean(false)
    private val sorting = AtomicBoolean(false)
    private val scope = CoroutineScope(SupervisorJob() + sorts.limitedParallelism(1) + CoroutineName("quic-trace-sorting"))

    /** Bytes of datagrams copied here since it was made. */
    val writtenBytes: Long get() = ring.writtenBytes

    /** Another holder of the memory; false, and none, where it was freed already. */
    fun hold(): Boolean = memory.fetchAndUpdate { it.with(1) } is Memory.HeldBy

    /** A holder writes no datagram any more. */
    fun letGo() {
        memory.update { it.with(-1) }
        // The sorting, which looks again after all it is asked, frees the memory.
        ask { }
    }

    /**
     * Frees the memory where nobody holds it and nothing waits: a lane that no connection uses is there only while its sink has something to
     * hear. Whoever held it since it was looked at has replaced what is looked at.
     */
    private fun freed(): Boolean {
        val now = memory.load()
        if (now !is Memory.HeldBy || now.holders > 0 || !ring.isEmpty || held > 0 || lanes.isNotEmpty()) return false
        if (!memory.compareAndSet(now, Memory.Freed)) return false
        // The application's factory may throw at its own memory; that nothing records here any more is so all the same.
        try {
            payloads.free()
        } finally {
            over(this)
        }
        return true
    }

    fun enqueue(event: Sorted.Event) {
        while (!ring.put(event)) if (!evictOldest()) return lost.lost(event.from, event.atNanos)
        startSorting()
    }

    fun enqueue(
        from: Queued.Datagrams,
        direction: TraceDirection,
        atNanos: Long,
        bytes: NativeBytes,
        offset: Int,
        length: Int,
    ) {
        while (!ring.put(from, direction, atNanos, bytes, offset, length)) if (!evictOldest()) return lost.lost(from.sink, atNanos)
        startSorting()
        if (ring.halfFull() && !toldHalf.load() && !toldHalf.exchange(true)) hurry()
    }

    /** Counted as taken once it is counted as lost, so that nobody finds everything taken and a loss not counted. */
    private fun evictOldest(): Boolean = ring.evictOldest(lost).also { evicted -> if (evicted) taken.addAndFetch(1).let { } }

    /** What is queued is sorted now, not when more has gathered: a connection ended, and its trace may be read. */
    fun hurry() {
        hurried.trySend(Unit)
    }

    /**
     * An event is lost before it was sorted: the oldest, or a new one that found the oldest still being put by another thread, which nobody
     * waits for. Allocates nothing but once for a recorder until the sorting has come.
     */
    private val lost = Lost { sink, atNanos -> if (sink.unsorted.add(atNanos)) lookAt(sink) }

    /** The sorting looks at [from]: at what it lost, and at what its factory answered. Never waits. */
    fun lookAt(from: OffLoopTraceSink) =
        ask {
            val seat = seatOf(from)
            if (seat is Seat.At) {
                removeUnused(seat.lane)
                leaveBehind(from, seat.lane)
            }
        }

    private fun ask(what: () -> Unit) {
        asked.trySend(what)
        hurry()
        startSorting()
    }

    private fun startSorting() {
        if (!sorting.load() && sorting.compareAndSet(expectedValue = false, newValue = true)) scope.startOwed(sort)
    }

    /** Sorts what is queued. However it ends, the next event finds that nobody sorts, and starts it again. */
    private val sort =
        object : OwedWork {
            override suspend fun work() {
                while (true) {
                    namedForTraces(::sortQueued)
                    if (freed()) return
                    clocks.monotonic.within(LINGER, elapsed = {}) { hurried.receive() }
                    if (ring.isEmpty && asked.isEmpty) return
                }
            }

            override fun onEnd(how: WorkEnd) {
                sorting.store(false)
                // Whoever found `sorting` set just before it was cleared started nothing: look once more.
                if (!ring.isEmpty || !asked.isEmpty) startSorting()
            }
        }

    private val toItsLane: (Sorted) -> Unit = ::put

    private fun sortQueued() {
        toldHalf.store(false)
        var since = 0
        while (ring.takeOldest(toItsLane)) {
            taken.addAndFetch(1).let { }
            if (++since == TELL_EVERY) {
                since = 0
                sortedSoFar()
            }
        }
        sortedSoFar()
    }

    private fun sortedSoFar() {
        val done = taken.load()
        while (true) (asked.tryReceive().getOrNull() ?: break)()
        begun.forEach(calls::start)
        begun.clear()
        while (waiters.isNotEmpty() && waiters.first().upTo <= done) waiters.removeFirst().sorted.complete(Unit)
    }

    private fun put(entry: Sorted) {
        val from = entry.from
        when (val seat = seatOf(from, entry.lostBefore)) {
            Seat.Nobody -> Unit
            is Seat.Waits -> {
                held++
                seat.held += entry
                val most = if (from.connection == Connection.LongOver) 0 else LateTraceSink.DEFAULT_HELD
                if (seat.held.size > most || held > capacity / ASIDE) letGoOldest(from, seat)
            }
            is Seat.At -> {
                if (gone > told && from.connection == Connection.Live) {
                    // Their own sinks cannot be told any more: whoever records next is, of all so far, for the last who was may be gone too.
                    val word = "$gone trace sink(s) let go of so far: their connections closed and too many others were stuck"
                    seat.lane.put(Sorted.Event(from, TraceEvent.Drop(entry.atNanos.nanoseconds, SINKS_GONE_TYPE, word)))
                    told = gone
                }
                seat.lane.put(entry)
                while (totals.waiting > capacity && seat.lane.waiting > share() && seat.lane.evictOldest()) Unit
                leaveBehind(from, seat.lane)
            }
        }
    }

    /** How many of the [capacity] events each lane where any wait may hold at least. */
    private fun share(): Int = maxOf(1, capacity / maxOf(1, totals.waitingLanes))

    private fun letGoOldest(
        from: OffLoopTraceSink,
        seat: Seat.Waits,
    ) {
        from.unsorted.add(seat.held.removeFirst().atNanos)
        held--
    }

    /**
     * Where [from]'s next event goes, once its sink heard of the [lost] events missing before it. Without an event at hand that is every loss
     * counted by now: whatever was let go of is older than all that still waits.
     */
    private fun seatOf(
        from: OffLoopTraceSink,
        lost: Long = from.unsorted.count,
    ): Seat {
        val before = from.seat.load()
        val now =
            when (before) {
                is Seat.Waits ->
                    when (val answer = from.answer.load()) {
                        FactoryAnswer.NotYet -> return before
                        FactoryAnswer.NoSink -> Seat.Nobody
                        is FactoryAnswer.Sink -> Seat.At(laneOf(answer.sink))
                    }
                // Its lane may be gone since the connection was over.
                is Seat.At -> if (from.connection == Connection.Live) before else Seat.At(laneOf(before.lane.sink))
                Seat.Nobody -> before
            }
        from.seat.store(now)
        if (now is Seat.At && lost > 0L) {
            from.unsorted.take(lost)
            now.lane.lost(lost, from.unsorted.lastNanos)
        }
        if (before is Seat.Waits) {
            held -= before.held.size
            if (now is Seat.At) {
                before.held.forEach(now.lane::put)
                if (from.connection == Connection.Live) {
                    now.lane.connections
                        .addAndFetch(1)
                        .let { }
                }
                leftBehind.remove(now.lane)
                now.lane.closed = maxOf(now.lane.closed, from.closed)
            }
        }
        return now
    }

    /** The one lane of [sink]. */
    private fun laneOf(sink: TraceSink): TraceLane =
        lanes.getOrPut(SinkItself(sink)) { TraceLane(sink, arena, totals, begun::add, calls::start) }

    /** [lane] goes once no connection uses it and its sink heard everything: it calls the sink no more, so another may. */
    private fun removeUnused(lane: TraceLane) {
        val key = SinkItself(lane.sink)
        if (lane.connections.load() == 0 && lane.heardAll && lanes[key] === lane) {
            lanes.remove(key)
            leftBehind.remove(lane)
        }
    }

    /** The connection of [from] is over. What its sink has not taken as long after as a close waits is let go of, but for the newest. */
    fun ended(from: OffLoopTraceSink) =
        ask {
            val seat = seatOf(from)
            from.connection = Connection.Over
            from.closed = ++closes
            if (seat is Seat.At) {
                seat.lane.closed = from.closed
                seat.lane.connections
                    .addAndFetch(-1)
                    .let { }
                removeUnused(seat.lane)
            }
            // What it recorded before may still be in the ring.
            if (seat is Seat.Waits || seat is Seat.At && seat.lane.isLeft || !ring.isEmpty) {
                scope.launch {
                    clocks.monotonic.within(RecorderSink.FLUSH_BOUND, elapsed = {}) { awaitCancellation() }
                    ask { waitedForLong(from) }
                }
            } else {
                from.connection = Connection.LongOver
            }
        }

    /** The factory of [from] did not answer in time, or its sink did not take what waits: that may not take up the room of the living. */
    private fun waitedForLong(from: OffLoopTraceSink) {
        from.connection = Connection.LongOver
        when (val seat = from.seat.load()) {
            Seat.Nobody -> Unit
            is Seat.Waits -> while (seat.held.isNotEmpty()) letGoOldest(from, seat)
            is Seat.At -> leaveBehind(from, seat.lane)
        }
    }

    /**
     * Once no close waits for [from], nor a later one for [lane], that keeps its newest events until [LEFT_BEHIND] others were left after it, and
     * its sink until [SINKS_LEFT] were; but one whose sink is being called stays, for that sink must not get a second lane.
     */
    private fun leaveBehind(
        from: OffLoopTraceSink,
        lane: TraceLane,
    ) {
        if (from.connection != Connection.LongOver || !lane.isLeft || lane.closed > from.closed) return
        while (lane.waiting > capacity / ASIDE / LEFT_BEHIND && lane.evictOldest()) Unit
        leftBehind.remove(lane)
        leftBehind += lane
        if (leftBehind.size > LEFT_BEHIND) while (leftBehind[leftBehind.size - 1 - LEFT_BEHIND].evictOldest()) Unit
        if (leftBehind.size <= SINKS_LEFT) return
        val oldest = leftBehind.firstOrNull { it.letGo() } ?: return
        leftBehind.remove(oldest)
        lanes.remove(SinkItself(oldest.sink))
        while (oldest.evictOldest()) Unit
        gone++
    }

    /**
     * Suspends until every event queued for [sink] before this call was heard by the application's sink, or lost and told of, for at most
     * [bound]. A connection's close calls it, so a trace read after `close()` returned holds the whole connection; a sink stuck for longer
     * than [bound] does not hold the close, and one that is stuck for another connection, or is not there yet, is not waited for at all.
     *
     * @return whether it was within [bound].
     */
    suspend fun flush(
        sink: OffLoopTraceSink,
        bound: Duration,
    ): Boolean =
        clocks.monotonic.within(bound, elapsed = { false }) {
            allSorted()
            val seat = sink.seat.load()
            if (seat is Seat.At) seat.lane.heard()
            true
        }

    /** Suspends until every event queued before this call was heard, or lost and told of. A sink that is not there yet is not waited for. */
    suspend fun drained() {
        allSorted()
        val all = CompletableDeferred<List<TraceLane>>()
        ask { all.complete(lanes.values.toList()) }
        all.await().forEach { it.heard() }
    }

    /** Suspends until every event queued before this call is in its lane, and the word of what was lost before too. */
    private suspend fun allSorted() {
        val waiter = Waiter(ring.putSoFar)
        ask { waiters += waiter }
        waiter.sorted.await()
    }

    companion object {
        /** Bytes of [payloads] for each entry: most datagrams of a transfer are longer, so the events between them have entries too. */
        private const val BYTES_FOR_ENTRY = 128

        /** The entries of a queue with [bytes] of memory for its datagrams: 65,536 for the default 8 MiB. */
        fun entriesFor(bytes: Int): Int = bytes / BYTES_FOR_ENTRY

        /** How long the sorting looks for another event before it ends. */
        val LINGER = 10.milliseconds

        /** Events sorted between two looks at who waits in a [flush], or asks. */
        private const val TELL_EVERY = 4096

        /** One part in so many of the room is for the events of sinks that are not there yet, and as much for the lanes left behind. */
        private const val ASIDE = 4

        /** The lanes left behind that keep their newest events. */
        private const val LEFT_BEHIND = 16

        /** The lanes left behind, those included, whose sinks are held to be told of what they lost. */
        private const val SINKS_LEFT = 1024

        /** The [TraceEvent.Drop.type] of the word that sinks were let go of. */
        const val SINKS_GONE_TYPE = "com.ditchoom.quic.quiche.trace.TraceDeliveryQueue.SinksLetGo"
    }
}

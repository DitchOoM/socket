package com.ditchoom.quic.quiche.trace

import com.ditchoom.io.Clocks
import com.ditchoom.quic.quiche.LincheckBudget
import com.ditchoom.quic.quiche.PathKey
import com.ditchoom.quic.quiche.core.conn.FlightArena
import com.ditchoom.quic.quiche.core.testing.nativeBytes
import com.ditchoom.trace.TraceDirection
import com.ditchoom.trace.TraceEvent
import com.ditchoom.trace.TraceSink
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Runnable
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Validate
import org.jetbrains.lincheck.datastructures.forClasses
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.CoroutineContext
import kotlin.test.Test
import kotlin.time.Duration.Companion.nanoseconds

/**
 * [TraceRing]'s lock-free protocol, model checked as a capture's connections and its delivery use it: two threads put
 * ([event], [datagram]), each making room by letting go of the oldest where every entry is taken, and one takes them out ([deliver]), which
 * gives the datagrams' memory back once their writer let go of it ([letGo]) and the ring is empty.
 *
 * An audit, not a linearizability specification: a put is claimed before it is published, so a delivery between the two finds nothing.
 * [audit] checks what every order must keep: a sink hears its events in the order they were recorded and none twice; every event is
 * delivered, evicted or refused to its recorder; a datagram is delivered with its own bytes or as overwritten; and none is read after its
 * memory went back.
 */
class TraceRingLincheckTest {
    /** Nothing is delivered here but by [deliver]. */
    private object Nobody : CoroutineDispatcher() {
        override fun dispatch(
            context: CoroutineContext,
            block: Runnable,
        ) = Unit
    }

    private enum class Memory { Held, LetGo, Freed }

    private val queue = TraceDeliveryQueue(Nobody, Clocks.System, UNUSED, ENTRIES)
    private val arena = FlightArena(PAYLOADS)
    private val ring = TraceRing(ENTRIES, arena)
    private val memory = AtomicReference(Memory.Held)
    private val violations = AtomicInteger()
    private val heard = AtomicInteger()
    private val lastHeard = IntArray(2)
    private val sinks = Array(2) { OffLoopTraceSink(TraceSink { }, queue) }
    private val hearing = { entry: Sorted ->
        missing(sinks.indexOf(entry.from), entry)
        hear(sinks.indexOf(entry.from), entry.event(arena))
    }
    private val datagrams = Queued.Datagrams(sinks[1], PathKey(4, 1, 0L, 1L))
    private val recorded = Array(2) { AtomicInteger() }
    private val refused = Array(2) { BooleanArray(MOST) }
    private val evicted = AtomicInteger()
    private val wrongGaps = AtomicInteger()

    /** What is told as lost before [entry] is what was let go of between it and the one heard before it: no more and no fewer. */
    private fun missing(
        recorder: Int,
        entry: Sorted,
    ) {
        val between = lastHeard[recorder] + 1 until entry.atNanos.toInt()
        entry.from.unsorted.take(entry.lostBefore)
        if (entry.lostBefore != between.count { !refused[recorder][it] }.toLong()) wrongGaps.incrementAndGet()
    }

    private val lost =
        Lost { sink, atNanos ->
            sink.unsorted.add(atNanos)
            evicted.incrementAndGet()
        }

    private fun hear(
        recorder: Int,
        event: TraceEvent,
    ) {
        // The word of a loss, not an event of the recorder's.
        if (event is TraceEvent.Drop) return
        heard.incrementAndGet()
        val n = event.at.inWholeNanoseconds.toInt()
        if (n <= lastHeard[recorder]) violations.incrementAndGet()
        lastHeard[recorder] = n
        if (event is TraceEvent.DgramOut && event.payloadHex != "0$n".repeat(LENGTH)) violations.incrementAndGet()
        if (recorder == 1 && memory.get() == Memory.Freed) violations.incrementAndGet()
    }

    @Operation(nonParallelGroup = "events")
    fun event() {
        val n = recorded[0].incrementAndGet()
        val queued = Sorted.Event(sinks[0], TraceEvent.TimerFired(n.toLong().nanoseconds))
        while (!ring.put(queued)) {
            if (!ring.evictOldest(lost)) {
                refused[0][n] = true
                return
            }
        }
    }

    @Operation(nonParallelGroup = "datagrams")
    fun datagram() {
        if (memory.get() != Memory.Held) return
        val n = recorded[1].incrementAndGet()
        for (i in 0 until LENGTH) BYTES.putByte(i, n.toByte())
        while (!ring.put(datagrams, TraceDirection.Out, n.toLong(), BYTES, 0, LENGTH)) {
            if (!ring.evictOldest(lost)) {
                refused[1][n] = true
                return
            }
        }
    }

    /** Only their writer lets go of the datagrams' memory, and it writes none after. */
    @Operation(nonParallelGroup = "datagrams")
    fun letGo() {
        memory.compareAndSet(Memory.Held, Memory.LetGo)
    }

    @Operation(nonParallelGroup = "delivery")
    fun deliver() {
        val letGo = memory.get() == Memory.LetGo
        while (ring.takeOldest(hearing)) Unit
        if (letGo && ring.isEmpty) memory.set(Memory.Freed)
    }

    /** After every thread has finished: what is left is delivered, and every event is accounted for. */
    @Validate
    fun audit() {
        while (ring.takeOldest(hearing)) Unit
        check(ring.isEmpty) { "an entry nobody can deliver is left" }
        check(violations.get() == 0) { "an event was heard twice, out of order, with another's bytes or after its memory went back" }
        check(wrongGaps.get() == 0) { "an event was told of more or fewer losses before it than there were" }
        val accounted = heard.get() + evicted.get() + refused.sumOf { one -> one.count { it } }
        check(accounted == recorded.sumOf { it.get() }) { "recorded ${recorded.sumOf { it.get() }}, accounted for $accounted" }
    }

    @Test
    fun modelCheckingTest() =
        ModelCheckingOptions()
            .iterations(LincheckBudget.scaled(40))
            .invocationsPerIteration(LincheckBudget.scaled(2_000))
            .threads(3)
            .actorsPerThread(3)
            .actorsBefore(2)
            .actorsAfter(0)
            .addGuarantee(forClasses { it.startsWith("com.ditchoom.buffer.") }.allMethods().ignore())
            .check(this::class)

    private companion object {
        const val ENTRIES = 2
        const val LENGTH = 4

        /** More events than one run records. */
        const val MOST = 16

        // Plain bytes the model checker does not follow, so every run may use the same: a run is one thread at a time, and starts with no reader.
        val PAYLOADS = nativeBytes(8 * LENGTH)
        val BYTES = nativeBytes(LENGTH)
        val UNUSED = nativeBytes(16)
    }
}

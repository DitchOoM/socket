package com.ditchoom.quic.quiche.trace

import com.ditchoom.io.Clocks
import com.ditchoom.quic.quiche.LincheckBudget
import com.ditchoom.quic.quiche.core.conn.FlightArena
import com.ditchoom.quic.quiche.core.testing.nativeBytes
import com.ditchoom.trace.TraceEvent
import kotlinx.coroutines.Dispatchers
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Validate
import org.jetbrains.lincheck.datastructures.forClasses
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.Continuation
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.startCoroutine
import kotlin.test.Test
import kotlin.time.Duration.Companion.nanoseconds

/**
 * [TraceLane] as its queue uses it: the sorting puts entries in ([event]), says what is missing ([lost]) and takes the oldest away ([evict]) while the lane's coroutine calls
 * the sink ([call]); and it may let go of it all ([letGo]), after which the sink is not called. [audit] checks what every order must keep: the sink hears its events in order and none twice, every other is counted in
 * a word that comes where it is missing, and once nothing runs any more everything is settled, so that a close that waits comes back and
 * the memory goes back.
 */
class TraceLaneLincheckTest {
    /** What the lane started, until [call] runs it. */
    private val started = AtomicReference<Started>(Started.Nothing)

    private sealed interface Started {
        data object Nothing : Started

        class Calls(
            val calls: Turn,
        ) : Started
    }

    private val twice = AtomicInteger()
    private val totals = LaneTotals(rested = {})
    private val lane =
        TraceLane(::hear, FlightArena(UNUSED), totals, ::start, ::start)
    private var recorded = 0
    private var next = 1
    private var violations = 0

    /** Whether the lane was let go of: its sink is called no more. */
    private var gone = false

    /** One coroutine at a time is what keeps the sink to one caller. */
    private fun start(calls: Turn) {
        if (!started.compareAndSet(Started.Nothing, Started.Calls(calls))) twice.incrementAndGet()
    }

    private fun hear(event: TraceEvent) {
        if (gone) violations++
        when (event) {
            is TraceEvent.Drop -> next += event.message.substringBefore(' ').toInt()
            else -> if (event.at.inWholeNanoseconds.toInt() != next++) violations++
        }
    }

    @Operation(nonParallelGroup = "sorting")
    fun event() {
        if (!gone) lane.put(Sorted.Event(recorder, TraceEvent.TimerFired((++recorded).toLong().nanoseconds)))
    }

    @Operation(nonParallelGroup = "sorting")
    fun evict() {
        lane.evictOldest()
    }

    /** An event that never got as far as the lane. */
    @Operation(nonParallelGroup = "sorting")
    fun lost() {
        if (!gone) lane.lost(1, (++recorded).toLong())
    }

    /** As its queue does with one that no connection uses. */
    @Operation(nonParallelGroup = "sorting")
    fun letGo() {
        if (gone || !lane.letGo()) return
        gone = true
        while (lane.evictOldest()) Unit
    }

    @Operation(nonParallelGroup = "calling")
    fun call() {
        while (true) {
            when (val now = started.get()) {
                Started.Nothing -> return
                is Started.Calls -> {
                    // It suspends nowhere, so it is over when this returns.
                    now.calls.work.startCoroutine(Continuation(EmptyCoroutineContext) { })
                    started.set(Started.Nothing)
                    now.calls.end()
                }
            }
        }
    }

    @Validate
    fun audit() {
        call()
        check(twice.get() == 0) { "two coroutines call one sink" }
        check(violations == 0) { "an event was heard twice, out of order, or after a gap no word told of" }
        check(gone || next == recorded + 1) { "recorded $recorded, heard or told of ${next - 1}" }
        check(gone || lane.heardAll && lane.waiting == 0L) { "something is never settled" }
        check(totals.waiting == 0L && totals.waitingLanes == 0) { "its room would never be another's" }
    }

    @Test
    fun modelCheckingTest() =
        ModelCheckingOptions()
            .iterations(LincheckBudget.scaled(40))
            .invocationsPerIteration(LincheckBudget.scaled(2_000))
            .threads(2)
            .actorsPerThread(4)
            .actorsBefore(1)
            .actorsAfter(0)
            .addGuarantee(forClasses { it.startsWith("com.ditchoom.buffer.") }.allMethods().ignore())
            .check(this::class)

    private companion object {
        val UNUSED = nativeBytes(16)

        /** Named by every event, and never asked. */
        val recorder = OffLoopTraceSink(TraceDeliveryQueue(Dispatchers.Default, Clocks.System, UNUSED, 2))
    }
}

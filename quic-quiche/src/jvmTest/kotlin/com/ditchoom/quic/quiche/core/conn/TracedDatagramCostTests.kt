package com.ditchoom.quic.quiche.core.conn

import com.ditchoom.io.Clocks
import com.ditchoom.io.loop.Nanos
import com.ditchoom.quic.quiche.PathKey
import com.ditchoom.quic.quiche.core.testing.nativeBytes
import com.ditchoom.quic.quiche.core.time.MonotonicClock
import com.ditchoom.quic.quiche.trace.OffLoopTraceSink
import com.ditchoom.quic.quiche.trace.QuicTraceRecorder
import com.ditchoom.quic.quiche.trace.TraceCapture
import com.ditchoom.quic.quiche.trace.TraceDeliveryQueue
import com.ditchoom.testshared.AllocationWindows
import com.ditchoom.trace.TraceEvent
import com.ditchoom.trace.TraceSink
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Runnable
import kotlin.coroutines.CoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.time.TimeSource

/**
 * What a traced datagram costs the loop that carries it: its bytes copied, and nothing else. The delivery is held here, so
 * every count is of the recording thread and none depends on how fast a machine delivers.
 */
class TracedDatagramCostTests {
    /** Keeps the delivery until [run]: what is recorded before then is all the loop's. */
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

    private val held = Held()
    private val delivery = TraceDeliveryQueue(held, Clocks.System, nativeBytes(PAYLOADS), ENTRIES)
    private val seen = ArrayList<TraceEvent>()

    private fun flight(sink: TraceSink) =
        ConnFlight(
            FlightSize(64),
            FlightArena(nativeBytes(4 * LENGTH)),
            PathKey(4, 1, 0L, 1L),
            TraceCapture.On(QuicTraceRecorder(OffLoopTraceSink(sink, delivery), TimeSource.Monotonic.markNow())),
            0L,
            MonotonicClock,
        )

    @Test
    fun aTracedDatagramAllocatesNothingOnItsLoopHoweverManyWait() {
        val flight = flight { }
        val bytes = nativeBytes(LENGTH)

        fun record(datagrams: Int) =
            repeat(datagrams) { n ->
                if (n % 2 == 0) flight.datagramOut(Nanos(n + 1L), bytes, 0, LENGTH) else flight.datagramIn(Nanos(n + 1L), bytes, 0, LENGTH)
            }
        // Past the queue's end too: what no longer fits is counted, which is the loop's work as well.
        record(20 * ENTRIES)
        val self = Thread.currentThread().id
        val before = AllocationWindows.allocatedBytes(self)
        record(COUNTED)
        val allocated = AllocationWindows.allocatedBytes(self) - before
        println("[traced datagram allocation] $allocated B for $COUNTED datagrams of $LENGTH bytes")
        // Less than a byte each: an allocation per datagram is sixteen at least.
        assertEquals(0L, allocated / COUNTED, "tracing $COUNTED datagrams allocated $allocated B on their loop")
    }

    @Test
    fun aTracedDatagramIsCopiedOnceIntoTheQueuesMemory() {
        val flight = flight { }
        val bytes = nativeBytes(LENGTH)
        val before = delivery.writtenBytes
        repeat(10) { flight.datagramOut(Nanos(1L), bytes, 0, LENGTH) }
        assertEquals(10L * LENGTH, delivery.writtenBytes - before)
    }

    /** The queue is full of entries: the oldest are lost and counted. Its memory is overwritten: the time and length stay. */
    @Test
    fun whatDoesNotFitIsCountedAndTheNewestIsWhole() {
        val flight = flight { seen += it }
        val bytes = nativeBytes(LENGTH)
        val recorded = ENTRIES + 5
        repeat(recorded) { n ->
            bytes.putByte(0, n.toByte())
            flight.datagramOut(Nanos(n.toLong()), bytes, 0, LENGTH)
        }
        assertEquals(emptyList<TraceEvent>(), seen, "a sink is never called where its events are recorded")
        held.run()
        val lost = assertIs<TraceEvent.Drop>(seen.first())
        assertEquals("5", lost.message.substringBefore(' '))
        assertEquals((5L until recorded).toList(), seen.drop(1).map { it.at.inWholeNanoseconds })
        val whole = PAYLOADS / LENGTH
        val (overwritten, kept) = seen.drop(1).partition { it is TraceEvent.DgramOverwritten }
        assertEquals(ENTRIES - whole, overwritten.size)
        assertEquals(
            (recorded - whole until recorded).map { it.toByte().toHexString() },
            kept.map { (it as TraceEvent.DgramOut).payloadHex.take(2) },
        )
    }

    private companion object {
        const val LENGTH = 1200
        const val ENTRIES = 64
        const val PAYLOADS = 32 * LENGTH
        const val COUNTED = 20_000
    }
}

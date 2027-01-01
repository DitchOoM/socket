package com.ditchoom.quic.quiche.core.conn

import com.ditchoom.address.IpFamily
import com.ditchoom.buffer.bytes
import com.ditchoom.io.Clocks
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.io.loop.Nanos
import com.ditchoom.quic.quiche.core.observe.FlightKind
import com.ditchoom.quic.quiche.core.observe.GateState
import com.ditchoom.quic.quiche.core.observe.HandOffOutcome
import com.ditchoom.quic.quiche.core.observe.Landed
import com.ditchoom.quic.quiche.core.observe.OpKind
import com.ditchoom.quic.quiche.core.observe.OpPlace
import com.ditchoom.quic.quiche.core.observe.OpThread
import com.ditchoom.quic.quiche.core.testing.StillClock
import com.ditchoom.quic.quiche.core.testing.nativeBytes
import com.ditchoom.quic.quiche.core.time.MonotonicClock
import com.ditchoom.quic.quiche.trace.LateTraceSink
import com.ditchoom.quic.quiche.trace.QuicTraceRecorder
import com.ditchoom.quic.quiche.trace.TraceCapture
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.trace.HandOffTag
import com.ditchoom.trace.TraceDirection
import com.ditchoom.trace.TraceEvent
import com.ditchoom.trace.TracePath
import com.ditchoom.trace.TraceSink
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.nanoseconds

/** The flight recorder writes the trace grammar the existing tools read, from records taken without allocating. */
class ConnFlightTests {
    private val peer = PeerKey.v4(443, 0x7F000001L)

    private fun datagram(vararg bytes: Int) =
        nativeBytes(bytes.size).also { memory ->
            bytes.forEachIndexed { i, b -> memory.owner.set(i, b.toByte()) }
        }

    @Test
    fun aDumpIsTheV1GrammarAndParsesBack() =
        recordedBlocking {
            val flight = ConnFlight(FlightSize(8), FlightArena(nativeBytes(64)), peer, TraceCapture.Off, originNanos = 100L, StillClock)
            flight.datagramOut(Nanos(150L), datagram(0xC0, 0x01, 0xFF), 0, 3)
            flight.datagramIn(Nanos(170L), datagram(0x40, 0x02), 0, 2)
            val events = ArrayList<TraceEvent>()
            flight.dump(TraceSink { events += it })

            val path = TracePath(IpFamily.V4, 443, 0L, 0x7F000001L)
            assertEquals(
                listOf(
                    TraceEvent.DgramOut(50.nanoseconds, 3.bytes, path, "c001ff"),
                    TraceEvent.DgramIn(70.nanoseconds, 2.bytes, path, "4002"),
                ),
                events,
            )
            events.forEach { assertEquals(it, TraceEvent.parse(it.toString())) }
        }

    /**
     * A caller's in-place send records each datagram's answer and the gate's moves in the connection's ring: a dump
     * writes them as HANDOFF and SEND_GATE lines among its datagrams, with the wait since the write.
     */
    @Test
    fun aDumpWritesTheSendsAnswersAndTheGatesMovesAmongTheDatagrams() =
        recordedBlocking {
            val flight = ConnFlight(FlightSize(8), FlightArena(nativeBytes(64)), peer, TraceCapture.Off, originNanos = 100L, StillClock)
            flight.datagramOut(Nanos(150L), datagram(0xC0, 0x01, 0xFF), 0, 3)
            flight.sends.handOff(160L, HandOffOutcome.WouldBlock, 3, 0xC001FFL, 150L)
            flight.sends.sendGate(160L, GateState.Full, 1)
            val events = ArrayList<TraceEvent>()
            flight.dump(TraceSink { events += it })

            assertEquals(
                listOf(
                    TraceEvent.DgramOut(50.nanoseconds, 3.bytes, TracePath(IpFamily.V4, 443, 0L, 0x7F000001L), "c001ff"),
                    TraceEvent.HandOff(60.nanoseconds, 3.bytes, "WouldBlock", 10.nanoseconds, HandOffTag.Known("0000000000c001ff")),
                    TraceEvent.SendGate(60.nanoseconds, "Full", 1),
                ),
                events,
            )
        }

    /** The hex of a payload is read a word at a time, and is the same for every length, start and wrap of the ring. */
    @Test
    fun aPayloadIsHexedTheSameWhereverItStartsAndWhereverTheRingWraps() {
        val capacity = 37
        for (start in 0 until capacity) {
            for (length in listOf(1, 7, 8, 9, 16, 23, capacity)) {
                val arena = FlightArena(nativeBytes(capacity))
                // Moves the write position to [start], so the payload begins there and may wrap.
                if (start > 0) arena.write(datagram(*IntArray(start) { 0 }), 0, start)
                val content = IntArray(length) { (it * 7 + start) and 0xFF }
                val at = arena.write(datagram(*content), 0, length)
                val expected = content.joinToString("") { it.toString(16).padStart(2, '0') }
                assertEquals(expected, (arena.hex(at, length) as ArenaRead.Hex).text, "start $start, length $length")
            }
        }
    }

    @Test
    fun aDumpMarksAPayloadTheArenaOverwroteAndATraceThatIsOnIsWrittenOnce() =
        recordedBlocking {
            val recorded = ArrayList<TraceEvent>()
            val capture = TraceCapture.On(QuicTraceRecorder(LateTraceSink.to { recorded += it }, Clocks.System.marks.markNow()))
            val arena = FlightArena(nativeBytes(4))
            val length = arena.capacity / 2 + 1
            val flight = ConnFlight(FlightSize(8), arena, peer, capture, originNanos = 0L, StillClock)
            flight.datagramOut(Nanos(1L), datagram(*IntArray(length) { 1 }), 0, length)
            flight.datagramOut(Nanos(2L), datagram(*IntArray(length) { 2 }), 0, length)
            flight.toTrace()
            flight.toTrace()
            assertEquals(listOf("01".repeat(length), "02".repeat(length)), recorded.map { (it as TraceEvent.DgramOut).payloadHex })
            val dumped = ArrayList<TraceEvent>()
            flight.dump(TraceSink { dumped += it })
            val path = TracePath(IpFamily.V4, 443, 0L, 0x7F000001L)
            assertEquals(
                listOf(
                    TraceEvent.DgramOverwritten(1.nanoseconds, TraceDirection.Out, length.bytes, path),
                    TraceEvent.DgramOut(2.nanoseconds, length.bytes, path, "02".repeat(length)),
                ),
                dumped,
            )
        }

    /**
     * The loop's arena is shared and small next to a long run, so an early datagram's payload is overwritten long before
     * the connection ends: its record still says when it crossed, which way, how long it was and on which path.
     */
    @Test
    fun aDatagramWhosePayloadTheArenaOverwroteStaysInTheDumpWithItsTimeAndLength() =
        recordedBlocking {
            val arena = FlightArena(nativeBytes(4))
            val flight = ConnFlight(FlightSize(8), arena, peer, TraceCapture.Off, originNanos = 0L, StillClock)
            flight.datagramIn(Nanos(1L), datagram(0xAA, 0xBB, 0xCC), 0, 3)
            flight.datagramOut(Nanos(2L), datagram(*IntArray(arena.capacity) { 1 }), 0, arena.capacity)
            flight.timerFired(Nanos(3L))
            val dumped = ArrayList<TraceEvent>()
            flight.dump(TraceSink { dumped += it })

            assertEquals(
                listOf(
                    "v1 1 DGRAM_IN_OVERWRITTEN 3 4:443:0:7f000001",
                    "v1 2 DGRAM_OUT ${arena.capacity} 4:443:0:7f000001 ${"01".repeat(arena.capacity)}",
                    "v1 3 TIMER_FIRED",
                ),
                dumped.map { it.toString() },
            )
            dumped.forEach { assertEquals(it, TraceEvent.parse(it.toString())) }
        }

    /** A connection's operation stages are written among its datagrams by time, as OP lines the trace reads back. */
    @Test
    fun anOperationsStagesAreWrittenAmongTheDatagramsByTime() =
        recordedBlocking {
            val flight =
                ConnFlight(FlightSize(8, ops = 8), FlightArena(nativeBytes(64)), peer, TraceCapture.Off, originNanos = 0L, StillClock)
            val ops = flight.ops.trail
            val read = ops.mark(OpKind.Read)
            ops.put(ops.claim(), 1L, FlightKind.OpSubmit, read, OpPlace.HandedToLoop.ordinal, 4L, 0L)
            flight.datagramIn(Nanos(2L), datagram(0xAA), 0, 1)
            ops.put(ops.claim(), 3L, FlightKind.OpWake, read, OpThread.Loop.ordinal, 4L, Landed.First.ordinal.toLong())
            val dumped = ArrayList<TraceEvent>()
            flight.dump(TraceSink { dumped += it })

            assertEquals(
                listOf(
                    "v1 1 OP SUBMITTED Read 0 4 HandedToLoop 0",
                    "v1 2 DGRAM_IN 1 4:443:0:7f000001 aa",
                    "v1 3 OP WOKEN Read 0 4 Loop/First 0",
                ),
                dumped.map { it.toString() },
            )
            dumped.forEach { assertEquals(it, TraceEvent.parse(it.toString())) }
        }

    /**
     * Connections on one loop share its arena, and another connection's writes can reach a payload before this one's
     * turn ends: a trace that is on still holds every datagram (CoreRecordingReplayTests lost one under a full suite).
     */
    @Test
    fun aTraceThatIsOnHoldsADatagramWhosePayloadAnotherConnectionOverwroteBeforeTheTurnEnded() =
        recordedBlocking {
            val recorded = ArrayList<TraceEvent>()
            val arena = FlightArena(nativeBytes(4))
            val traced =
                ConnFlight(
                    FlightSize(8),
                    arena,
                    peer,
                    TraceCapture.On(
                        QuicTraceRecorder(
                            LateTraceSink.to {
                                recorded += it
                            },
                            Clocks.System.marks.markNow(),
                        ),
                    ),
                    0L,
                    MonotonicClock,
                )
            val other = ConnFlight(FlightSize(8), arena, peer, TraceCapture.Off, 0L, StillClock)
            traced.datagramIn(Nanos(1L), datagram(0xAA, 0xBB, 0xCC), 0, 3)
            other.datagramOut(Nanos(2L), datagram(*IntArray(arena.capacity) { 1 }), 0, arena.capacity)
            traced.toTrace()
            assertEquals(listOf("aabbcc"), recorded.map { (it as TraceEvent.DgramIn).payloadHex })
        }
}

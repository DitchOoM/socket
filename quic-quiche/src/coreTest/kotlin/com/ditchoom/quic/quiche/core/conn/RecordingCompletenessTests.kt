package com.ditchoom.quic.quiche.core.conn

import com.ditchoom.io.Clocks
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.io.loop.Nanos
import com.ditchoom.quic.OwedMoment
import com.ditchoom.quic.quiche.CarryOrder
import com.ditchoom.quic.quiche.MultipathId
import com.ditchoom.quic.quiche.QuicRole
import com.ditchoom.quic.quiche.QuicheApi
import com.ditchoom.quic.quiche.QuicheConn
import com.ditchoom.quic.quiche.QuicheRecvInfo
import com.ditchoom.quic.quiche.StubQuicheApi
import com.ditchoom.quic.quiche.core.observe.DriverCall
import com.ditchoom.quic.quiche.core.stream.WriteEnd
import com.ditchoom.quic.quiche.core.testing.nativeBytes
import com.ditchoom.quic.quiche.core.time.LoopClock
import com.ditchoom.quic.quiche.trace.LateTraceSink
import com.ditchoom.quic.quiche.trace.QuicTraceRecorder
import com.ditchoom.quic.quiche.trace.TraceCapture
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.trace.TraceEvent
import com.ditchoom.trace.TraceSink
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** A trace holds every record of its connection, however many one turn makes, or a line of it says what it does not hold. */
class RecordingCompletenessTests {
    private val traced = ArrayList<TraceEvent>()
    private val capture = TraceCapture.On(QuicTraceRecorder(LateTraceSink.to { traced += it }, Clocks.System.marks.markNow()))
    private val clock = LoopClock { Nanos(1L) }

    private fun flight(
        capture: TraceCapture,
        records: Int = RING,
        ops: Int = 0,
    ) = ConnFlight(FlightSize(records, ops), FlightArena(nativeBytes(64)), PeerKey.v4(1, 1L), capture, 0L, clock)

    private fun ConnFlight.write(stream: Long) = actions.streamWrite(stream, 1, 1, WriteEnd.More.ordinal)

    @Test
    fun aTurnThatRecordsMoreThanTheRingHoldsLosesNothingFromItsTrace() =
        recordedBlocking {
            val flight = flight(capture)
            repeat(MANY) { flight.write(it.toLong()) }
            flight.toTrace()
            assertEquals(List(MANY) { it.toLong() }, traced.map { (it as TraceEvent.StreamWrite).streamId })
        }

    /** The two halves of a stream's account are one line, wherever the ring is when they come. */
    @Test
    fun anAccountInTwoRecordsIsOneLineWhereverTheRingFills() =
        recordedBlocking {
            for (before in 0..RING * 2) {
                traced.clear()
                val flight = flight(capture)
                repeat(before) { flight.write(it.toLong()) }
                flight.actions.owed(OwedMoment.CloseIssued, 4L, 30L, 20L, 10L)
                flight.toTrace()
                assertEquals(before + 1, traced.size, "$before records before it")
                assertEquals(TraceEvent.StreamOwed(traced.last().at, "CloseIssued", 4L, 30L, 20L, 10L), traced.last())
            }
        }

    @Test
    fun aRecordingWithoutItsOldestRecordsSaysSo() =
        recordedBlocking {
            val flight = flight(TraceCapture.Off)
            repeat(MANY) { flight.write(it.toLong()) }
            val dumped = ArrayList<TraceEvent>()
            flight.dump(TraceSink { dumped += it })
            assertEquals(RING + 1, dumped.size)
            assertTrue("$RING of $MANY" in (dumped.first() as TraceEvent.Drop).message, dumped.first().toString())
        }

    /** Whoever holds a valid connection id can send from any number of addresses: they cost a recording a bounded table. */
    @Test
    fun addressesPastTheBoundEndTheRecordingsClaimAndGetNoNumber() =
        recordedBlocking {
            val stub = StubQuicheApi()
            // The stub keeps every arrival it is told of; this many are only counted here.
            val api =
                object : QuicheApi by stub {
                    override fun connRecv(
                        conn: QuicheConn,
                        buf: Long,
                        bufLen: Int,
                        recvInfo: QuicheRecvInfo,
                    ) = 0
                }
            val flight = flight(capture)
            val calls = RecordedCalls(api, QuicRole.Server, PeerKey.v4(1, 1L), flight.actions, clock)
            val conn = QuicheConn(1L)
            for (n in 1..STRANGERS) {
                val address = n.toLong()
                stub.registerSockAddr(address, 1 + n % 60_000, n.toLong())
                val info = calls.recvInfoNew(address, 16, 0L, 16)
                calls.connRecv(conn, 0L, 0, info)
                calls.recvInfoFree(info)
            }
            flight.toTrace()
            val made = traced.map { it as TraceEvent.DriverCall }
            assertTrue(made.maxOf { it.path } <= MOST_PATHS, "the highest number is ${made.maxOf { it.path }}")
            val ends = made.filter { it.call == DriverCall.Edition.name }
            assertEquals(listOf(0L to 1L), ends.map { it.a to it.b }, "the claim ends once")
            assertEquals(MOST_PATHS, made.indexOf(ends.single()) + 1, "the last address that has a number comes before it")
        }

    /** What is done with several paths is in no recording: one of a connection whose ends agreed on them says so, once, whether or not one is opened. */
    @Test
    fun severalPathsEndTheRecordingsClaim() =
        recordedBlocking {
            for (role in listOf(QuicRole.Client, QuicRole.Server)) {
                traced.clear()
                val flight = flight(capture)
                val calls = RecordedCalls(StubQuicheApi(), role, PeerKey.v4(1, 1L), flight.actions, clock)
                repeat(3) {
                    when (role) {
                        is QuicRole.Client -> calls.connCarryOnPath(QuicheConn(1L), CarryOrder.on(MultipathId.First))
                        is QuicRole.Server -> calls.connAnswerWhereAsked(QuicheConn(1L))
                    }
                }
                flight.toTrace()
                assertEquals(listOf(0L to 2L), traced.map { it as TraceEvent.DriverCall }.map { it.a to it.b }, "$role")
            }
        }

    private companion object {
        const val RING = 8
        const val MANY = 100
        const val STRANGERS = 70_000
        const val MOST_PATHS = 256
    }
}

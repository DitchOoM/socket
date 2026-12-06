package com.ditchoom.socket.quic.core.conn

import com.ditchoom.socket.quic.PathKey
import com.ditchoom.socket.quic.QuicError
import com.ditchoom.socket.quic.core.path.AtLimit
import com.ditchoom.socket.quic.core.stream.WriteEnd
import com.ditchoom.socket.quic.core.testing.nativeBytes
import com.ditchoom.socket.quic.core.time.MonotonicClock
import com.ditchoom.socket.quic.trace.TraceCapture
import com.ditchoom.socket.testkit.trace.TraceEvent
import com.ditchoom.socket.testkit.trace.TraceSink
import java.lang.management.ManagementFactory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * What a connection's driver hands quiche is recorded on every write, close, id and pass, so recording it allocates
 * nothing: a ring of longs, written in place. The records read back as the trace lines a replay follows; a pass that
 * wrote nothing and ended nothing is not recorded.
 */
class DriverActionsAllocationTests {
    private val flight =
        ConnFlight(FlightSize(64), FlightArena(nativeBytes(64)), PathKey(4, 1, 0L, 1L), TraceCapture.Off, 0L, MonotonicClock)
    private val close = QuicError.ApplicationError(7L)

    @Test
    fun recordingTheDriversActionsAllocatesNothing() {
        fun cycle() {
            flight.actions.streamWrite(4L, 600, 600, WriteEnd.More.ordinal)
            flight.actions.streamWrite(4L, 0, -1, WriteEnd.Finish.ordinal)
            flight.passed(Wrote.Refused)
            flight.actions.idIssued(3L, AtLimit.PushOut.ordinal)
            flight.actions.closeAsked(close)
        }
        repeat(WARM_UP) { cycle() }
        val threads = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean
        val self = Thread.currentThread().id
        val before = threads.getThreadAllocatedBytes(self)
        repeat(CYCLES) { cycle() }
        val perCycle = (threads.getThreadAllocatedBytes(self) - before).toDouble() / CYCLES
        println("[core driver-action recording allocation] %.2f B per cycle of five records".format(perCycle))
        assertTrue(perCycle < 1.0, "recording the driver's actions allocated %.2f B per cycle".format(perCycle))
    }

    @Test
    fun theRecordsReadBackAsTheirTraceLines() {
        flight.actions.streamWrite(4L, 600, 512, WriteEnd.More.ordinal)
        flight.actions.streamWrite(4L, 0, -15, WriteEnd.Finish.ordinal)
        flight.passed(Wrote.All)
        flight.passed(Wrote.ClockMismatch)
        flight.actions.idIssued(3L, AtLimit.Refuse.ordinal)
        flight.actions.closeAsked(close)
        flight.actions.closeAsked(QuicError.NoError)
        val lines = ArrayList<TraceEvent>()
        flight.dump(TraceSink { lines += it })

        assertEquals(
            listOf(
                "STREAM_WRITE 4 600 512 More",
                "STREAM_WRITE 4 0 -15 Finish",
                "PASS 0 ClockMismatch",
                "ID_ISSUED 3 Refuse",
                "CLOSE_ASKED Application 7",
                "CLOSE_ASKED Transport 0",
            ),
            lines.map { it.toString().substringAfter(' ').substringAfter(' ') },
        )
    }

    private companion object {
        const val WARM_UP = 20_000
        const val CYCLES = 20_000
    }
}

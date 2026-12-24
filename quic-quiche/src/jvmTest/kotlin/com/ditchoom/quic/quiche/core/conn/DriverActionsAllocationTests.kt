package com.ditchoom.quic.quiche.core.conn

import com.ditchoom.io.Clocks
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.quiche.PathKey
import com.ditchoom.quic.quiche.core.path.AtLimit
import com.ditchoom.quic.quiche.core.stream.WriteEnd
import com.ditchoom.quic.quiche.core.testing.StillClock
import com.ditchoom.quic.quiche.core.testing.nativeBytes
import com.ditchoom.quic.quiche.core.time.MonotonicClock
import com.ditchoom.quic.quiche.trace.LateTraceSink
import com.ditchoom.quic.quiche.trace.QuicTraceRecorder
import com.ditchoom.quic.quiche.trace.TraceCapture
import com.ditchoom.testshared.AllocationWindows
import com.ditchoom.trace.TraceEvent
import com.ditchoom.trace.TraceSink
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
        ConnFlight(FlightSize(64), FlightArena(nativeBytes(64)), PathKey(4, 1, 0L, 1L), TraceCapture.Off, 0L, StillClock)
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
        val self = Thread.currentThread().id
        val perCycle = AllocationWindows.smallestOn(self, ROUNDS) { repeat(CYCLES / ROUNDS) { cycle() } }.toDouble() / (CYCLES / ROUNDS)
        println("[core driver-action recording allocation] %.2f B per cycle of five records".format(perCycle))
        assertTrue(perCycle < 1.0, "recording the driver's actions allocated %.2f B per cycle".format(perCycle))
    }

    private fun traced(records: Int = 64) =
        ConnFlight(
            FlightSize(records),
            FlightArena(nativeBytes(64)),
            PathKey(4, 1, 0L, 1L),
            TraceCapture.On(QuicTraceRecorder(LateTraceSink.to { }, Clocks.System.marks.markNow())),
            0L,
            MonotonicClock,
        )

    /** A traced connection's pass that found quiche dry is one record after anything reached quiche, and none after another such. */
    @Test
    fun aTracedDryPassIsRecordedOnceAfterSomethingReachedQuiche() {
        val traced = traced()
        traced.passed(Wrote.All)
        traced.timerFired(MonotonicClock.now())
        repeat(3) { traced.passed(Wrote.All) }
        traced.actions.idIssued(3L, AtLimit.Refuse.ordinal)
        traced.passed(Wrote.Paced)
        traced.passed(Wrote.All)
        val lines = ArrayList<TraceEvent>()
        traced.dump(TraceSink { lines += it })
        assertEquals(
            listOf("TIMER_FIRED", "PASS 0 All", "ID_ISSUED 3 Refuse", "PASS 0 All"),
            lines.map { it.toString().substringAfter(' ').substringAfter(' ') },
        )
    }

    /** Recording alone: the ring holds all of it, as one that fills writes its records to the trace, whose lines are objects. */
    @Test
    fun recordingATracedDryPassAllocatesNothing() {
        val traced = traced(records = 2 * (WARM_UP + CYCLES))

        fun cycle() {
            traced.actions.idIssued(3L, AtLimit.Refuse.ordinal)
            traced.passed(Wrote.All)
        }
        repeat(WARM_UP) { cycle() }
        val self = Thread.currentThread().id
        val perCycle = AllocationWindows.smallestOn(self, ROUNDS) { repeat(CYCLES / ROUNDS) { cycle() } }.toDouble() / (CYCLES / ROUNDS)
        assertTrue(perCycle < 1.0, "recording a dry pass allocated %.2f B".format(perCycle))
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
        const val ROUNDS = 4
    }
}

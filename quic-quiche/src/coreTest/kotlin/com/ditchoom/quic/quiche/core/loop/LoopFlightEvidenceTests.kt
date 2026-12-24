package com.ditchoom.quic.quiche.core.loop

import com.ditchoom.buffer.bytes
import com.ditchoom.io.loop.LoopPort
import com.ditchoom.io.loop.Nanos
import com.ditchoom.io.loop.NextDue
import com.ditchoom.io.loop.Poller
import com.ditchoom.io.loop.PollerAnswer
import com.ditchoom.io.loop.ReadyTokens
import com.ditchoom.io.loop.SocketRef
import com.ditchoom.io.loop.WakeCause
import com.ditchoom.io.loop.WriteInterest
import com.ditchoom.io.loop.pool.FixedPool
import com.ditchoom.quic.quiche.core.life.ConnEnd
import com.ditchoom.quic.quiche.core.sched.CallerLanes
import com.ditchoom.quic.quiche.core.sched.Flushed
import com.ditchoom.quic.quiche.core.sched.LoopWork
import com.ditchoom.quic.quiche.core.sched.SendPort
import com.ditchoom.quic.quiche.core.testing.FakeIo
import com.ditchoom.quic.quiche.core.testing.RecordingWork
import com.ditchoom.quic.quiche.core.testing.VirtualClock
import com.ditchoom.quic.quiche.core.testing.batchWith
import com.ditchoom.quic.quiche.core.testing.nativeBytes
import com.ditchoom.quic.quiche.core.udp.BatchLimits
import com.ditchoom.quic.quiche.core.udp.ReceiveBatch
import com.ditchoom.quic.quiche.core.udp.ReceiveBuffer
import com.ditchoom.quic.quiche.core.udp.SendBatchResult
import com.ditchoom.quic.quiche.core.udp.UdpError
import com.ditchoom.trace.EndedLoop
import com.ditchoom.trace.FlightEvidence
import com.ditchoom.trace.KeepStart
import com.ditchoom.trace.KeptRecord
import com.ditchoom.trace.TraceEvent
import kotlinx.coroutines.Runnable
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.nanoseconds

/**
 * A loop that stops while evidence is kept hands on what it counted and its own recording: a datagram its socket
 * refused for want of room, the wait that ended when the socket was writable, and the hand-off after it, whose wait
 * since the write is the whole hold.
 */
class LoopFlightEvidenceTests {
    @Test
    fun aStoppedLoopHandsOnItsCountsItsWakesAndEachDatagramsRefusalAndHandOff() {
        val clock = VirtualClock(Nanos(1_000L))
        val poller = WritableAfter(clock, 137.milliseconds.inWholeNanoseconds)
        val loop =
            Loop(
                id = 1,
                name = "evidence-test",
                poller = poller,
                clock = clock,
                receive = ReceiveBatch(FixedPool(1) { ReceiveBuffer(it, nativeBytes(1500)) }, BatchLimits(1, 1500)),
                freeOnStop = { },
            )
        val io = FakeIo()
        val socket = SendPort(io, loop.port, CallerLanes.None, RecordingWork(), loop.counts, loop.callerCounts)
        val batch = batchWith(1, writtenNanos = 1_000L)
        // A recorded test body may keep evidence already: then this test reads what is kept and leaves it kept.
        val start = FlightEvidence.keep()
        var kept = emptyList<KeptRecord>()
        try {
            clock.at = Nanos(2_000L)
            io.onSend = { SendBatchResult.Partial(0, UdpError.WouldBlock) }
            assertEquals(Flushed.Full, socket.flush(batch, loop.flight.ring, clock.at))
            poller.onWait = {
                io.onSend = { SendBatchResult.AllTaken }
                loop.port.submit(Flush { socket.flush(batch, loop.flight.ring, clock.at) })
                loop.close(Runnable { })
            }
            loop.run()
            kept = FlightEvidence.kept()
        } finally {
            if (start == KeepStart.Started) FlightEvidence.release()
        }
        val ended = kept.filterIsInstance<EndedLoop>().single { it.name == "evidence-test" }
        assertEquals(1L, ended.tally.sendRefusals, "the refused send is counted")
        assertEquals(1L, ended.tally.datagramsOut, "the datagram the second send took is counted")
        val tag =
            ended.events
                .filterIsInstance<TraceEvent.HandOff>()
                .first()
                .tag
        val handedOffAt = 1_000L.nanoseconds + 137.milliseconds
        assertEquals(
            listOf(
                TraceEvent.HandOff(1_000L.nanoseconds, 100.bytes, "WouldBlock", 1_000L.nanoseconds, tag),
                TraceEvent.SendGate(1_000L.nanoseconds, "Full", 1),
                TraceEvent.Wake(handedOffAt, "Writable", 137.milliseconds),
                TraceEvent.SendGate(handedOffAt, "Open", 1),
                TraceEvent.HandOff(handedOffAt, 100.bytes, "Sent", handedOffAt, tag),
            ),
            ended.events,
        )
    }
}

/** Work that runs [body] on the loop. */
private class Flush(
    private val body: () -> Unit,
) : LoopWork() {
    override fun run(port: LoopPort<LoopWork, ConnEnd>) = body()

    override fun gone(end: ConnEnd) = Unit
}

/** A poller whose first wait lasts [waitNanos] on [clock], runs [onWait] and ends writable; every later one is woken. */
private class WritableAfter(
    private val clock: VirtualClock,
    private val waitNanos: Long,
) : Poller {
    var onWait: () -> Unit = { }
    private var waits = 0

    override fun add(
        socket: SocketRef,
        token: Int,
    ): PollerAnswer = PollerAnswer.Taken

    override fun remove(token: Int) = Unit

    override fun interest(
        token: Int,
        write: WriteInterest,
    ): PollerAnswer = PollerAnswer.Taken

    override fun await(
        until: NextDue,
        ready: ReadyTokens,
        now: Nanos,
    ): WakeCause {
        if (waits++ > 0) return WakeCause.Woken
        clock.at = Nanos(now.value + waitNanos)
        onWait()
        return WakeCause.Writable
    }

    override fun wake() = Unit

    override fun close() = Unit
}

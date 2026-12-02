package com.ditchoom.socket.quic.core.loop

import com.ditchoom.socket.quic.NextDue
import com.ditchoom.socket.quic.core.life.ConnEnd
import com.ditchoom.socket.quic.core.pool.FixedPool
import com.ditchoom.socket.quic.core.ready.Poller
import com.ditchoom.socket.quic.core.ready.ReadyTokens
import com.ditchoom.socket.quic.core.ready.SocketRef
import com.ditchoom.socket.quic.core.ready.WakeCause
import com.ditchoom.socket.quic.core.ready.WriteInterest
import com.ditchoom.socket.quic.core.sched.CallerLanes
import com.ditchoom.socket.quic.core.sched.Flushed
import com.ditchoom.socket.quic.core.sched.LoopPort
import com.ditchoom.socket.quic.core.sched.LoopWork
import com.ditchoom.socket.quic.core.sched.SendPort
import com.ditchoom.socket.quic.core.testing.FakeIo
import com.ditchoom.socket.quic.core.testing.RecordingWork
import com.ditchoom.socket.quic.core.testing.VirtualClock
import com.ditchoom.socket.quic.core.testing.batchWith
import com.ditchoom.socket.quic.core.testing.nativeBytes
import com.ditchoom.socket.quic.core.time.Nanos
import com.ditchoom.socket.quic.core.udp.BatchLimits
import com.ditchoom.socket.quic.core.udp.ReceiveBatch
import com.ditchoom.socket.quic.core.udp.ReceiveBuffer
import com.ditchoom.socket.quic.core.udp.SendBatchResult
import com.ditchoom.socket.quic.core.udp.UdpError
import com.ditchoom.socket.testkit.trace.EndedLoop
import com.ditchoom.socket.testkit.trace.FlightEvidence
import com.ditchoom.socket.testkit.trace.KeepStart
import com.ditchoom.socket.testkit.trace.KeptRecord
import com.ditchoom.socket.testkit.trace.TraceEvent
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
        val batch = batchWith(1, written = Nanos(1_000L))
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
                TraceEvent.HandOff(1_000L.nanoseconds, 100, "WouldBlock", 1_000L.nanoseconds, tag),
                TraceEvent.SendGate(1_000L.nanoseconds, "Full", 1),
                TraceEvent.Wake(handedOffAt, "Writable", 137.milliseconds),
                TraceEvent.SendGate(handedOffAt, "Open", 1),
                TraceEvent.HandOff(handedOffAt, 100, "Sent", handedOffAt, tag),
            ),
            ended.events,
        )
    }
}

/** Work that runs [body] on the loop. */
private class Flush(
    private val body: () -> Unit,
) : LoopWork() {
    override fun run(port: LoopPort) = body()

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
    ) = Unit

    override fun remove(token: Int) = Unit

    override fun interest(
        token: Int,
        write: WriteInterest,
    ) = Unit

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

package com.ditchoom.quic.quiche.core.loop

import com.ditchoom.buffer.writeBytes
import com.ditchoom.io.loop.LoopPort
import com.ditchoom.io.loop.Nanos
import com.ditchoom.io.loop.NextDue
import com.ditchoom.quic.quiche.PathKey
import com.ditchoom.quic.quiche.PinAnswer
import com.ditchoom.quic.quiche.QuicheApi
import com.ditchoom.quic.quiche.QuicheClockPin
import com.ditchoom.quic.quiche.QuicheConn
import com.ditchoom.quic.quiche.QuicheRecvInfo
import com.ditchoom.quic.quiche.SendTarget
import com.ditchoom.quic.quiche.core.life.ConnEnd
import com.ditchoom.quic.quiche.core.observe.failure
import com.ditchoom.quic.quiche.core.sched.LoopWork
import com.ditchoom.quic.quiche.core.testing.ConnRig
import com.ditchoom.quic.quiche.core.testing.EchoQuiche
import com.ditchoom.quic.quiche.core.testing.VirtualClock
import com.ditchoom.quic.quiche.core.time.ClockBase
import com.ditchoom.quic.quiche.core.time.QuicheTime
import com.ditchoom.quic.quiche.core.udp.ArrivedOn
import com.ditchoom.quic.quiche.core.udp.BatchCapability
import com.ditchoom.quic.quiche.core.udp.DatagramBatchIo
import com.ditchoom.quic.quiche.core.udp.ReceiveBatch
import com.ditchoom.quic.quiche.core.udp.ReceiveBatchResult
import com.ditchoom.quic.quiche.core.udp.ReceiveBuffer
import com.ditchoom.quic.quiche.core.udp.Reopened
import com.ditchoom.quic.quiche.core.udp.SendBatch
import com.ditchoom.quic.quiche.core.udp.SendBatchResult
import com.ditchoom.quic.quiche.core.udp.SocketClosed
import com.ditchoom.quic.quiche.core.udp.SocketProbe
import com.ditchoom.quic.quiche.core.udp.UdpError
import kotlinx.coroutines.Runnable
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * One pass of [Loop] as a function of its inputs and the time: a fake socket, a connection whose quiche echoes every
 * datagram, a clock that is a number.
 */
class LoopPassTests {
    @Test
    fun aPassEchoesEveryWaitingDatagramWithOneSend() {
        val rig = Rig()
        repeat(3) { rig.io.arrive(byteArrayOf(it.toByte(), 7), peer(it)) }

        rig.loop.pass(Nanos(0))

        assertEquals(1, rig.io.sendCalls)
        assertEquals(listOf(0, 1, 2).map { listOf(it, 7) }, rig.io.sent.map { it.bytes.map(Byte::toInt) })
        // One connection, one path: every reply goes to that path's peer. Per-sender replies are a server's (step 4).
        assertEquals(List(3) { SendTarget.ConnectedPeer }, rig.io.sent.map { it.target })
    }

    @Test
    fun aDeadlineFiresInThePassAtItsTimeAndNotBefore() {
        val rig = Rig()
        var fired = 0
        rig.loop.port.arm(Nanos(100), Runnable { fired++ })

        val next = rig.loop.pass(Nanos(50))
        assertEquals(0, fired)
        assertEquals(NextDue.at(100L), next)

        rig.loop.pass(Nanos(100))
        assertEquals(1, fired)
    }

    @Test
    fun submittedWorkRunsInTheNextPass() {
        val rig = Rig()
        var ran = 0
        rig.loop.port.submit(
            object : LoopWork() {
                override fun run(port: LoopPort<LoopWork, ConnEnd>) {
                    ran++
                }

                override fun gone(end: ConnEnd) = Unit
            },
        )
        assertEquals(0, ran)
        rig.loop.pass(Nanos(0))
        assertEquals(1, ran)
    }

    @Test
    fun aFullSocketKeepsTheDatagramForTheNextPass() {
        val rig = Rig()
        rig.io.arrive(byteArrayOf(1), peer(1))
        rig.io.refuseNext(UdpError.WouldBlock)

        rig.loop.pass(Nanos(0))
        assertEquals(0, rig.io.sent.size)

        rig.loop.pass(Nanos(1))
        assertEquals(listOf(listOf(1)), rig.io.sent.map { it.bytes.map(Byte::toInt) })
    }

    @Test
    fun anyOtherRefusalDropsThatDatagramOnly() {
        val rig = Rig()
        rig.io.arrive(byteArrayOf(1), peer(1))
        rig.io.arrive(byteArrayOf(2), peer(2))
        rig.io.refuseNext(UdpError.HostUnreachable)

        rig.loop.pass(Nanos(0))
        rig.loop.pass(Nanos(1))

        assertEquals(listOf(listOf(2)), rig.io.sent.map { it.bytes.map(Byte::toInt) })
        assertEquals(1L, rig.loop.counts.sendRefusals)
    }

    @Test
    fun outputLargerThanTheBatchIsSentInTheSamePass() {
        val rig = Rig(maxDatagrams = 2)
        repeat(5) { rig.io.arrive(byteArrayOf(it.toByte()), peer(it)) }

        rig.loop.pass(Nanos(0))

        assertEquals(5, rig.io.sent.size)
        assertEquals(3, rig.io.sendCalls)
    }

    @Test
    fun aFloodIsTakenAtMostOneBoundPerPass() {
        val rig = Rig()
        val flood = MAX_PER_PASS + MAX_PER_PASS / 2
        repeat(flood) { rig.io.arrive(byteArrayOf(1), peer(it)) }

        rig.loop.pass(Nanos(0))
        assertEquals(MAX_PER_PASS.toLong(), rig.loop.counts.datagramsIn)

        rig.loop.pass(Nanos(1))
        assertEquals(flood.toLong(), rig.loop.counts.datagramsIn)
    }

    @Test
    fun anEchoedDatagramCostsOneClockReadWhenQuicheReadsItAndNoneWhenItIsWritten() {
        // On a device whose clocksource is the HPET a read of the clock traps to the host: a pass reads it per datagram
        // only where the stamp needs it, when quiche reads a datagram; a write's datagrams share one reading.
        fun readsToEcho(datagrams: Int): Long {
            val clock = VirtualClock()
            val io = ScriptedIo()
            repeat(datagrams) { io.arrive(byteArrayOf(it.toByte()), peer(it)) }
            val rig = ConnRig(EchoQuiche(), io = io, clock = clock)
            clock.reads = 0
            rig.loop.pass(Nanos(0))
            assertEquals(datagrams, io.sent.size, "every datagram was echoed")
            return clock.reads
        }
        val one = readsToEcho(1)
        val twenty = readsToEcho(20)
        assertTrue(twenty - one <= 19, "clock reads: $one to echo 1 datagram, $twenty to echo 20")
    }

    @Test
    fun aPassThatPinsLibquicheReadsTheClockPerSocketAndPerTurnNeverPerDatagram() {
        // On the Android 9 and 10 emulators a clock read traps to the host (HPET, ~13 us), and the core and libquiche read
        // it some 60 times per echo between them. Pinned, libquiche reads none: the core reads once after a socket gave
        // datagrams and once per turn, and quiche, the write and the recording take those readings.
        fun echo(datagrams: Int): Pair<Long, List<Long>> {
            val clock = VirtualClock(Nanos(PASS_AT), ClockBase.Libquiche)
            val pin = RecordingPin()
            val io = ScriptedIo()
            repeat(datagrams) { io.arrive(byteArrayOf(it.toByte()), peer(it)) }
            val rig = ConnRig(EchoQuiche(), io = io, clock = clock, time = QuicheTime.Pinned(pin))
            clock.reads = 0
            rig.loop.pass(Nanos(PASS_AT))
            assertEquals(datagrams, io.sent.size, "every datagram was echoed")
            assertEquals(1, pin.unpins, "libquiche was released when the pass ended")
            return clock.reads to pin.pins
        }
        val (one, onePins) = echo(1)
        val (twenty, twentyPins) = echo(20)
        assertEquals(one, twenty, "clock reads to echo 1 datagram and 20 in one pinned pass")
        assertTrue(twenty <= 2, "one read after the socket gave datagrams and one for the turn: $twenty")
        assertEquals(onePins, twentyPins, "libquiche was pinned as often for 20 datagrams as for 1")
    }

    @Test
    fun aStallInsideASocketReadIsInTheTimeLibquicheReadsItsDatagramsAt() {
        // A slow host can stall between its poll and the read returning datagrams. quiche measures its round trips to when
        // it read them, so the pin it reads them under is taken after the read, not when the pass began.
        val clock = VirtualClock(Nanos(PASS_AT), ClockBase.Libquiche)
        val pin = RecordingPin()
        val io = ScriptedIo()
        io.arrive(byteArrayOf(1), peer(0))
        io.duringReceive = { clock.at = Nanos(PASS_AT + READ_STALL) }
        val quiche = PinReadingEcho(pin)
        val rig = ConnRig(quiche, io = io, clock = clock, time = QuicheTime.Pinned(pin))
        rig.loop.pass(Nanos(PASS_AT))
        assertEquals(listOf(PASS_AT + READ_STALL), quiche.readAt, "the time libquiche read the datagram at")
    }

    @Test
    fun datagramsTheIoHoldsAreReadWithoutWaitingForAnotherOne() {
        // Whole messages waiting inside the io are invisible to the poller: a pass cut short by the per-pass bound must
        // leave the loop's next pass due at once, and that pass must finish the backlog with nothing new arriving.
        val rig = Rig()
        rig.io.holdsBacklog = true
        val flood = MAX_PER_PASS + MAX_PER_PASS / 2
        repeat(flood) { rig.io.arrive(byteArrayOf(1), peer(it)) }

        val next = rig.loop.pass(Nanos(0))
        assertEquals(MAX_PER_PASS.toLong(), rig.loop.counts.datagramsIn)
        assertEquals(NextDue.at(0L), next, "with datagrams held inside the io the loop must not sleep")

        val last = rig.loop.pass(Nanos(1))
        assertEquals(flood.toLong(), rig.loop.counts.datagramsIn, "the backlog is delivered with no new datagram")
        assertEquals(NextDue.None, last, "and once it is empty the loop may sleep")
    }

    @Test
    fun aLoopThatFailsEndsItsConnectionsAndAnswersLaterWorkAsGone() {
        val failure = IllegalStateException("planted")
        val rig = Rig()
        var gone = 0
        rig.loop.port.submit(
            object : LoopWork() {
                override fun run(port: LoopPort<LoopWork, ConnEnd>) = throw failure

                override fun gone(end: ConnEnd) = Unit
            },
        )

        rig.loop.run()

        val end =
            assertIs<ConnEnd.LoopFailed>(
                rig.conn.sink.ended
                    .single(),
                "the loop stopped and ended its connection, once",
            )
        assertSame(failure, end.loop.failure)
        rig.loop.port.submit(
            object : LoopWork() {
                override fun run(port: LoopPort<LoopWork, ConnEnd>) = Unit

                override fun gone(end: ConnEnd) {
                    gone++
                }
            },
        )
        assertEquals(1, gone, "work handed to a stopped loop is answered as gone")
    }

    private fun peer(n: Int) = PathKey(family = 4, port = 1000 + n, hi = 0L, lo = 0x7F000001L)
}

private const val PASS_AT = 5_000_000L

private const val READ_STALL = 30_000_000L

/** An echo that notes the instant libquiche is pinned to as it reads each datagram. */
private class PinReadingEcho(
    private val pin: RecordingPin,
    private val echo: EchoQuiche = EchoQuiche(),
) : QuicheApi by echo {
    val readAt = ArrayList<Long>()

    override fun connRecv(
        conn: QuicheConn,
        buf: Long,
        bufLen: Int,
        recvInfo: QuicheRecvInfo,
    ): Int {
        readAt += pin.pins.last()
        return echo.connRecv(conn, buf, bufLen, recvInfo)
    }
}

/** A clock pin that records each pin's time and counts its releases. */
private class RecordingPin : QuicheClockPin {
    val pins = ArrayList<Long>()
    var unpins = 0

    override fun pinMonotonic(nanos: Long): PinAnswer {
        pins += nanos
        return PinAnswer.Pinned
    }

    override fun unpin() {
        unpins++
    }
}

private class ScriptedIo : DatagramBatchIo {
    class Sent(
        val bytes: ByteArray,
        val target: SendTarget,
    )

    private class Arrival(
        val bytes: ByteArray,
        val from: PathKey,
    )

    override val capability: BatchCapability = BatchCapability.OneByOne
    private val arrivals = ArrayDeque<Arrival>()
    private val refusals = ArrayDeque<UdpError>()
    val sent = ArrayList<Sent>()
    var sendCalls = 0

    /** Answers [ReceiveBatchResult.GotWithBacklog] while arrivals remain, as an io holding whole messages does. */
    var holdsBacklog = false

    fun arrive(
        bytes: ByteArray,
        from: PathKey,
    ) = arrivals.addLast(Arrival(bytes, from))

    fun refuseNext(error: UdpError) = refusals.addLast(error)

    override fun send(batch: SendBatch): SendBatchResult {
        sendCalls++
        for (n in 0 until batch.pending) {
            if (refusals.isNotEmpty()) return SendBatchResult.Partial(n, refusals.removeFirst())
            val storage = batch.storage.owner
            storage.setLimit(batch.offsetOf(n) + batch.lengthOf(n))
            storage.position(batch.offsetOf(n))
            sent.add(Sent(storage.readByteArray(batch.lengthOf(n)), batch.targetOf(n)))
        }
        return SendBatchResult.AllTaken
    }

    /** Runs inside each receive call, before it returns: a slow host's stall in its socket read. */
    var duringReceive: () -> Unit = {}

    override fun receive(into: ReceiveBatch): ReceiveBatchResult {
        duringReceive()
        var got = 0
        while (arrivals.isNotEmpty()) {
            val buffer = into.take()
            if (buffer !is ReceiveBuffer) break
            val arrival = arrivals.removeFirst()
            val memory = buffer.bytes.owner
            memory.resetForWrite()
            memory.writeBytes(arrival.bytes)
            into.received(buffer, arrival.bytes.size, arrival.from, ArrivedOn.Unreported)
            got++
        }
        return when {
            got == 0 -> ReceiveBatchResult.Nothing
            holdsBacklog && arrivals.isNotEmpty() -> ReceiveBatchResult.GotWithBacklog
            else -> ReceiveBatchResult.Got
        }
    }

    override fun probe(): SocketProbe = SocketProbe.Open

    override fun reopen(): Reopened = Reopened.SameEndpoint

    override fun close(): SocketClosed = SocketClosed
}

private class Rig(
    maxDatagrams: Int = 64,
) {
    val io = ScriptedIo()
    val conn = ConnRig(EchoQuiche(), io = io, maxDatagrams = maxDatagrams)
    val loop = conn.loop
}

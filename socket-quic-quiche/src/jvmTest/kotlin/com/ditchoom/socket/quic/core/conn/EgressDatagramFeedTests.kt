package com.ditchoom.socket.quic.core.conn

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.socket.quic.PathKey
import com.ditchoom.socket.quic.QuicheApi
import com.ditchoom.socket.quic.QuicheConn
import com.ditchoom.socket.quic.QuicheSendInfo
import com.ditchoom.socket.quic.StubQuicheApi
import com.ditchoom.socket.quic.core.life.QuicheConnRef
import com.ditchoom.socket.quic.core.observe.ConnCounts
import com.ditchoom.socket.quic.core.testing.nativeBytes
import com.ditchoom.socket.quic.core.testing.stubClientPaths
import com.ditchoom.socket.quic.core.time.MonotonicClock
import com.ditchoom.socket.quic.core.time.Nanos
import com.ditchoom.socket.quic.core.udp.BatchLimits
import com.ditchoom.socket.quic.core.udp.SendBatch
import com.ditchoom.socket.quic.network
import com.ditchoom.socket.quic.trace.TraceCapture
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * A write's feed of queued datagrams into quiche when quiche's output runs dry. quiche answers done with datagrams still
 * in its queue only when the path holds it back (its congestion window, the anti-amplification limit): feeding it more
 * then makes no packet, so the write ends with one dry call. A quiche whose queue emptied is fed again and writes on.
 */
class EgressDatagramFeedTests {
    /**
     * A quiche whose datagram queue holds at most [capacity] and that writes one datagram per packet while its window
     * lets it write [window] more packets; then it answers done.
     */
    private class WindowedQuiche(
        private val capacity: Int,
        var window: Int,
        private val inner: StubQuicheApi = StubQuicheApi(),
    ) : QuicheApi by inner {
        var holds = 0
        var sends = 0
        var written = 0

        init {
            inner.dgramMaxWritableBytes = PAYLOAD
        }

        override fun connDgramSend(
            conn: QuicheConn,
            buf: Long,
            bufLen: Int,
        ): Int {
            if (holds == capacity) return DONE
            holds++
            return bufLen
        }

        override fun connDgramSendQueueLen(conn: QuicheConn): Int = holds

        override fun connSend(
            conn: QuicheConn,
            buf: Long,
            bufLen: Int,
            sendInfo: QuicheSendInfo,
        ): Int {
            sends++
            if (holds == 0 || window == 0) return DONE
            holds--
            window--
            written++
            return PACKET
        }
    }

    private val flight =
        ConnFlight(FlightSize(16), FlightArena(nativeBytes(8192)), PathKey(4, 1, 0L, 1L), TraceCapture.Off, 0L, MonotonicClock)

    @Test
    fun aQuicheTheWindowHoldsBackIsNotFedAgainOnceItRanDry() {
        val quiche = WindowedQuiche(capacity = 2, window = 1)
        val q = QuicheConnRef(quiche, QuicheConn(1L))
        val datagrams = datagramsOf(q, queued = 5)
        val out = SendBatch(nativeBytes(8 * 1500), BatchLimits(8, 1500))

        assertEquals(Wrote.All, Egress(q, ConnCounts(), { Nanos(0) }).write(out, stubClientPaths(q), flight, datagrams))

        assertEquals(1, quiche.written, "the window lets one packet go")
        assertEquals(2, quiche.sends, "one packet, then the one call that found quiche done with datagrams it still held")
    }

    @Test
    fun aQuicheWhoseQueueEmptiedIsFedAgainAndWritesTheRest() {
        val quiche = WindowedQuiche(capacity = 2, window = Int.MAX_VALUE)
        val q = QuicheConnRef(quiche, QuicheConn(1L))
        val datagrams = datagramsOf(q, queued = 5)
        val out = SendBatch(nativeBytes(8 * 1500), BatchLimits(8, 1500))

        assertEquals(Wrote.All, Egress(q, ConnCounts(), { Nanos(0) }).write(out, stubClientPaths(q), flight, datagrams))

        assertEquals(5, quiche.written, "every queued datagram went, two at a time")
        assertEquals(5, out.pending)
        assertEquals(8, quiche.sends, "five packets and three calls that found quiche's queue empty, the last ending the write")
    }

    /** A connection's datagrams with [queued] waiting to be sent. */
    private fun datagramsOf(
        q: QuicheConnRef,
        queued: Int,
    ): Datagrams {
        val counts = ConnCounts()
        val rule = DatagramRule.On(1, AgeBound.Unbounded, 16, Overflow.RefuseNew, AgeBound.Unbounded)
        val sender = rule.sender(q, BufferFactory.network(), { Nanos(0) }, counts).also { it.readRoom() }
        val payload = BufferFactory.network().allocate(PAYLOAD)
        repeat(queued) {
            payload.position(0)
            sender.queue.offer(payload, PAYLOAD)
        }
        payload.freeIfNeeded()
        return Datagrams.On(DatagramBox(q, 16, AgeBound.Unbounded, BufferFactory.network(), counts, DatagramGate.Open), sender)
    }

    private companion object {
        const val PAYLOAD = 100
        const val PACKET = 140
        const val DONE = -1
    }
}

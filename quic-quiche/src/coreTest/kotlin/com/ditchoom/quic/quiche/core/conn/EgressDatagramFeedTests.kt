package com.ditchoom.quic.quiche.core.conn

import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.io.loop.Nanos
import com.ditchoom.quic.quiche.PathKey
import com.ditchoom.quic.quiche.QuicheApi
import com.ditchoom.quic.quiche.QuicheConn
import com.ditchoom.quic.quiche.QuicheSendInfo
import com.ditchoom.quic.quiche.StubQuicheApi
import com.ditchoom.quic.quiche.core.life.ConnEnd
import com.ditchoom.quic.quiche.core.life.QuicheConnRef
import com.ditchoom.quic.quiche.core.observe.ConnCounts
import com.ditchoom.quic.quiche.core.testing.FixtureGiveBack
import com.ditchoom.quic.quiche.core.testing.nativeBytes
import com.ditchoom.quic.quiche.core.testing.stubClientPaths
import com.ditchoom.quic.quiche.core.time.MonotonicClock
import com.ditchoom.quic.quiche.core.udp.BatchLimits
import com.ditchoom.quic.quiche.core.udp.SendBatch
import com.ditchoom.quic.quiche.trace.TraceCapture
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

        /** Runs each time quiche answers done: a sender that queues another datagram while the write ran, as a caller on another thread does. */
        var whenDry: () -> Unit = {}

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
            if (holds == 0 || window == 0) return DONE.also { whenDry() }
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

    /**
     * A sender that queues one more datagram each time quiche runs dry, [times] in all, is fed what it queued: each feed moves
     * one datagram, not a full hand-off, and each is a refill after a dry call, counted, which the write's calls are bounded by.
     */
    @Test
    fun aSenderThatQueuesWhileTheWriteRunsGetsOneDryCallPerRefill() {
        val quiche = WindowedQuiche(capacity = 8, window = Int.MAX_VALUE)
        val q = QuicheConnRef(quiche, QuicheConn(1L))
        val counts = ConnCounts()
        var late = 3
        val datagrams = datagramsOf(q, queued = 1, counts = counts) { offer -> quiche.whenDry = { if (late-- > 0) offer() } }
        val out = SendBatch(nativeBytes(8 * 1500), BatchLimits(8, 1500))

        assertEquals(Wrote.All, Egress(q, counts, { Nanos(0) }).write(out, stubClientPaths(q), flight, datagrams))

        assertEquals(4, quiche.written, "the datagram queued before, and the three queued while the write ran")
        assertEquals(3, counts.datagramRefillsAfterDry, "each datagram queued while the write ran was fed by one refill after a dry call")
        assertEquals(
            quiche.written + counts.datagramRefillsAfterDry + 1,
            quiche.sends.toLong(),
            "a call per packet, one per refill, and the last that ended the write",
        )
    }

    /** A connection's datagrams with [queued] waiting to be sent. */
    private fun datagramsOf(
        q: QuicheConnRef,
        queued: Int,
        counts: ConnCounts = ConnCounts(),
        late: (offer: () -> Unit) -> Unit = {},
    ): Datagrams {
        val rule = DatagramRule.On(1, AgeBound.Unbounded, 16, Overflow.RefuseNew, AgeBound.Unbounded)
        val sender = rule.sender(q, BufferPool.io, { Nanos(0) }, counts).also { it.readRoom() }
        val payload = BufferPool.io.allocate(PAYLOAD.bytes)
        repeat(queued) {
            payload.position(0)
            sender.queue.offer(payload, PAYLOAD)
        }
        late { payload.position(0).also { sender.queue.offer(payload, PAYLOAD) } }
        // The queue took pooled runs for the datagrams it holds: the test ends it, as a connection's end does.
        FixtureGiveBack.register {
            sender.queue.close(ConnEnd.Released)
            payload.freeIfNeeded()
        }
        return Datagrams.On(DatagramBox(q, 16, AgeBound.Unbounded, BufferPool.io, counts, DatagramGate.Open), sender)
    }

    private companion object {
        const val PAYLOAD = 100
        const val PACKET = 140
        const val DONE = -1
    }
}

package com.ditchoom.quic.quiche.core.conn

import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.io.datagram.ReceiveResult
import com.ditchoom.io.loop.LoopPort
import com.ditchoom.io.loop.Span
import com.ditchoom.quic.quiche.QuicPathStats
import com.ditchoom.quic.quiche.StubQuicheApi
import com.ditchoom.quic.quiche.core.life.ConnEnd
import com.ditchoom.quic.quiche.core.path.MoveWanted
import com.ditchoom.quic.quiche.core.path.PathNews
import com.ditchoom.quic.quiche.core.path.PathNewsCell
import com.ditchoom.quic.quiche.core.path.Rebinds
import com.ditchoom.quic.quiche.core.path.Silence
import com.ditchoom.quic.quiche.core.path.SilenceRule
import com.ditchoom.quic.quiche.core.path.SocketAsk
import com.ditchoom.quic.quiche.core.sched.LoopWork
import com.ditchoom.quic.quiche.core.testing.AS_MEANT
import com.ditchoom.quic.quiche.core.testing.ConnRig
import com.ditchoom.quic.quiche.core.testing.FakeIo
import com.ditchoom.quic.quiche.core.testing.put
import com.ditchoom.quic.quiche.core.time.RttPrior
import com.ditchoom.quic.quiche.core.udp.EndpointLinks
import com.ditchoom.quic.quiche.core.udp.ReceiveBatch
import com.ditchoom.quic.quiche.core.udp.SocketTicket
import com.ditchoom.trace.TraceEvent
import com.ditchoom.trace.TraceSink
import kotlin.math.roundToInt
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.nanoseconds
import kotlin.time.Duration.Companion.seconds

/**
 * What a datagram that acknowledges only packets sent long before a rebind opened does to that rebind. RFC 9002 §5.1 takes such an
 * acknowledgement as a round trip of its whole length (25 s to 106 s on a phone whose cellular sends sat in a queue), and §6.2.1 has
 * it reset the probe backoff; neither says anything of whether a path that takes 106 s for a round trip is one to stay on, and RFC 9000 §9
 * leaves moving to the endpoint. A packet sent after the rebind opened and acknowledged shows that the path answers now; one sent before
 * it shows only that the path answered then.
 */
class LateAcknowledgementRebindTests {
    /** Each round trip a queue that emptied late was measured to have. */
    @Test
    fun anAcknowledgementOfAPacketSentBeforeTheRebindOpenedDoesNotGiveTheRebindUp() {
        val gaveUp = ArrayList<String>()
        for (roundTrip in LATE) {
            val f = Fixture()
            f.silentWithARebindOpen()
            f.answers(to = NEXT - 1, roundTrip)
            val marks = f.marks()
            if ("RebindGaveUp" in marks || f.asks.any { it is SocketAsk.CloseBeside }) gaveUp += "$roundTrip: $marks"
        }
        assertTrue(
            gaveUp.isEmpty(),
            "an acknowledgement of packets sent before the rebind opened gave it up after a round trip of: $gaveUp",
        )
    }

    /** The control: the path that carries answers a packet sent after the rebind opened; that is the path answering now. */
    @Test
    fun anAcknowledgementOfAPacketSentAfterTheRebindOpenedGivesTheRebindUp() {
        val f = Fixture()
        f.silentWithARebindOpen()
        f.answers(to = NEXT, 200.milliseconds)
        assertTrue("RebindGaveUp" in f.marks(), "the flight: ${f.marks()}")
        assertTrue(f.asks.any { it is SocketAsk.CloseBeside }, "the rebind's socket was kept: ${f.asks}")
    }

    /** A late answer does not keep the rebind open for good: the path's next answer, to a packet sent since, still gives it up. */
    @Test
    fun anAnswerThatCountsGivesTheRebindUpAfterALateOneDidNot() {
        val f = Fixture()
        f.silentWithARebindOpen()
        f.answers(to = NEXT - 1, 42.seconds)
        assertTrue("RebindGaveUp" !in f.marks(), "precondition: the late answer gave it up")
        f.answers(to = NEXT, 200.milliseconds)
        assertTrue("RebindGaveUp" in f.marks(), "the flight: ${f.marks()}")
    }

    /** Only an answer to what is sent from now on counts, so the path that carries is asked at once: a path that lives answers before the new one. */
    @Test
    fun aRebindAsksThePathThatCarriesToo() {
        val f = Fixture()
        f.api.peerAcknowledges = false
        f.goSilent()
        val before = f.api.ackElicitingCount
        f.rebind()
        f.lastAsked()
        assertEquals(before + 1, f.api.ackElicitingCount, "what was asked of the path that carries with the rebind")
    }

    /**
     * The wait before the next rebind is doubled by a rebind that proved needless and by nothing else: in the next silence the second ask waits
     * twice as long where a packet sent since was answered as where the answer was late and the rebind's socket then failed.
     */
    @Test
    fun onlyAnAnswerThatCountsDoublesTheWaitBeforeTheNextRebind() {
        val needless = Fixture()
        needless.silentWithARebindOpen()
        needless.answers(to = NEXT, 200.milliseconds)
        val late = Fixture()
        late.silentWithARebindOpen()
        late.answers(to = NEXT - 1, 42.seconds)
        late.work(besideLostWork(late.lastAsked()))
        late.runFor(100.milliseconds)
        val first = Rebinds.FIRST_WAIT.nanos.nanoseconds
        assertEquals(first * 2, late.waitOfTheNextSilence().roundedTo(TICK.milliseconds / 10), "a late answer changed the wait")
        assertEquals(
            first * 4,
            needless.waitOfTheNextSilence().roundedTo(TICK.milliseconds / 10),
            "a needless rebind did not double the wait",
        )
    }

    private class Fixture {
        val api = StubQuicheApi().apply { availableDcids = SPARE_IDS }
        val asks = ArrayList<SocketAsk>()
        val io = Arrivals()

        /** When each socket was asked for. */
        private val opens = ArrayList<Long>()
        private val cell = PathNewsCell()
        val rig =
            ConnRig(
                api,
                io = io,
                silence = SilenceRule(Silence.On, Span(30 * SECOND), cell, AS_MEANT),
                ask = { asked ->
                    asks += asked
                    if (asked is SocketAsk.OpenBeside) opens += now
                },
            )
        var now = START
        var probes = 0L
            private set

        init {
            api.pathStats = listOf(stats(0L))
            api.connTimeout = TICK.milliseconds
            rig.pass(now)
        }

        fun news(): PathNews = cell.read()

        fun lastAsked(): SocketTicket = asks.filterIsInstance<SocketAsk.OpenBeside>().last().ticket

        fun goSilent() {
            var ticks = 0
            api.connTimeout = Duration.ZERO
            work(TakeATurn())
            while (news() != PathNews.Silent && ticks++ < SILENCE_TICKS) {
                api.pathStats = listOf(stats(++probes))
                api.connTimeout = Duration.ZERO
                passAt(now + TICK_NANOS)
            }
            api.connTimeout = null
            passAt(now + 1)
            assertEquals(PathNews.Silent, news(), "the rig's path never went silent")
        }

        /** The path went silent with [NEXT] packets sent, and a rebind has a socket of its own. */
        fun silentWithARebindOpen() {
            api.nextPacket = NEXT
            api.peerAcknowledges = false
            goSilent()
            rebind()
            moved(lastAsked())
        }

        /** A datagram arrives that acknowledges packet [to] of the path that carries, after a round trip of [rtt]; the connection has sent more since. */
        fun answers(
            to: Long,
            rtt: Duration,
        ) {
            api.nextPacket = NEXT * 2
            api.answeredTo = to + 1
            api.pathStats = listOf(stats(probes, rtt))
            arrive()
            runFor(100.milliseconds)
        }

        /** The path falls silent again and is asked, each new socket failing at once: how long the second ask waits after the first. */
        fun waitOfTheNextSilence(): Duration {
            goSilent()
            val before = opens.size
            rebind()
            moved(lastAsked())
            work(besideLostWork(lastAsked()))
            runFor(10.seconds)
            check(opens.size >= before + 2) { "the ladder asked no more: $opens" }
            return (opens[before + 1] - opens[before]).nanoseconds
        }

        fun rebind() = work(rebindWork(MoveWanted(PORT_ZERO, RttPrior.CONFIGURED)))

        fun moved(ticket: SocketTicket) = work(openedWork(MoveTo(OTHER, RttPrior.CONFIGURED, ticket)))

        fun arrive() {
            io.pending = 1
            rig.endpoint.readable(rig.endpoint.token)
            passAt(now + 1_000_000L)
        }

        fun runFor(span: Duration) {
            val end = now + span.inWholeNanoseconds
            var passes = 0
            while (true) {
                val due = rig.pass(now).fold({ Long.MAX_VALUE }, { it })
                if (due > end) break
                if (++passes > MOST_PASSES) throw AssertionError("the connection asked for $passes wakes in $span, the last at once")
                passAt(maxOf(due, now + 1))
            }
            passAt(end)
        }

        fun passAt(at: Long) {
            now = at
            rig.pass(at)
        }

        fun work(work: ConnWork) {
            rig.conn.submit(work)
            passAt(now + 1)
        }

        fun marks(): List<String> {
            val recorded = ArrayList<TraceEvent>()
            rig.loop.port.submit(Dump(rig, TraceSink { recorded += it }))
            rig.pass(now)
            rig.pass(now)
            return recorded.filterIsInstance<TraceEvent.PathState>().map { it.phase }
        }
    }

    private class TakeATurn : ConnWork() {
        override fun run(inside: Inside) = Unit

        override fun gone(end: ConnEnd) = Unit
    }

    private class Arrivals : EndpointLinks by FakeIo() {
        var pending = 0

        override fun receive(
            ticket: SocketTicket,
            into: ReceiveBatch,
        ): ReceiveResult {
            if (pending == 0) return ReceiveResult.Empty
            while (pending > 0) {
                pending--
                into.put(0, 100, PeerKey.v4(443, 0x7F000001L))
            }
            return ReceiveResult.Got(1)
        }
    }

    private class Dump(
        private val rig: ConnRig,
        private val sink: TraceSink,
    ) : LoopWork() {
        override fun run(port: LoopPort<LoopWork, ConnEnd>) =
            rig.conn.submit(
                object : ConnWork() {
                    override fun run(inside: Inside) = inside.dump(sink)

                    override fun gone(end: ConnEnd) = Unit
                },
            )

        override fun gone(end: ConnEnd) = Unit
    }

    private companion object {
        const val SECOND = 1_000_000_000L
        const val START = SECOND
        const val SPARE_IDS = 4L
        const val SILENCE_TICKS = 100
        const val MOST_PASSES = 10_000
        const val TICK = 100
        const val TICK_NANOS = 100_000_000L

        /** The number of the first packet sent after the rebind opened: an acknowledgement of one below it says nothing of now. */
        const val NEXT = 1_000L
        val LATE = listOf(25.seconds, 29.seconds, 42.seconds, 71.seconds, 106.seconds)
        val PORT_ZERO = PeerKey.v4(0, 0x7F000001L)
        val OTHER = PeerKey.v4(0, 0x7F000002L)

        fun Duration.roundedTo(step: Duration): Duration = step * (this / step).roundToInt()

        fun stats(
            probes: Long,
            rtt: Duration = Duration.ZERO,
        ) = QuicPathStats(
            local = PeerKey.Unknown,
            remote = PeerKey.Unknown,
            validationState = 0,
            active = true,
            recv = 0,
            sent = 0,
            lost = 0,
            retrans = 0,
            totalPtoCount = probes,
            rtt = rtt,
            minRtt = Duration.ZERO,
            maxRtt = rtt,
            rttvar = Duration.ZERO,
            cwnd = 0,
            sentBytes = 0,
            recvBytes = 0,
            lostBytes = 0,
            streamRetransBytes = 0,
            pmtu = 0,
            deliveryRate = 0,
        )
    }
}

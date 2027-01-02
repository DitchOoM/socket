package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.io.loop.Nanos
import com.ditchoom.io.loop.Span
import com.ditchoom.network.NetworkId
import com.ditchoom.network.StandbyLink
import com.ditchoom.quic.quiche.PeerMigrationPermission
import com.ditchoom.quic.quiche.core.conn.Carried
import com.ditchoom.quic.quiche.core.conn.CarriedCell
import com.ditchoom.quic.quiche.core.loop.Telling
import com.ditchoom.quic.quiche.core.path.Acks
import com.ditchoom.quic.quiche.core.path.ActiveProbes
import com.ditchoom.quic.quiche.core.path.ClientMachineTests
import com.ditchoom.quic.quiche.core.path.Need
import com.ditchoom.quic.quiche.core.path.NetworkChange
import com.ditchoom.quic.quiche.core.path.NextRung
import com.ditchoom.quic.quiche.core.path.PathFacts
import com.ditchoom.quic.quiche.core.path.PathNews
import com.ditchoom.quic.quiche.core.path.PathNewsCell
import com.ditchoom.quic.quiche.core.path.PathSilence
import com.ditchoom.quic.quiche.core.path.PeerTerms
import com.ditchoom.quic.quiche.core.path.Silence
import com.ditchoom.quic.quiche.core.path.SilenceRule
import com.ditchoom.quic.quiche.core.testing.AS_MEANT
import com.ditchoom.quic.quiche.core.testing.StillClock
import com.ditchoom.quic.quiche.core.time.RttPrior
import com.ditchoom.quic.quiche.core.time.WakeSink
import com.ditchoom.quic.quiche.core.time.WakeState
import com.ditchoom.quic.quiche.core.udp.SocketPin
import com.ditchoom.quic.quiche.core.udp.SocketTicket
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.transport.network.DefaultRoute
import com.ditchoom.transport.network.IntoVpn
import com.ditchoom.transport.network.StandbySource
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The radio claimed for a default path that stopped answering, and an acknowledgement that comes late. One of packets sent before the path
 * stopped says only that it answered then (a queue on the way that empties: 25 s to 106 s measured), as for a rebind
 * ([com.ditchoom.quic.quiche.core.conn.LateAcknowledgementRebindTests]): the radio is kept and the search goes on. One of a packet sent
 * since says the default path answers now, and the radio is given back. Virtual time: the silence watch is driven by hand, its facts are
 * the packet numbers a test sets.
 */
class LateAcknowledgementStandbyTests {
    /** What quiche says: the next packet number and one past the largest acknowledged, as a test sets them. */
    private class Facts : PathFacts by ClientMachineTests.Rig() {
        var next = 0L
        var answered = 0L

        override fun activeProbes() = ActiveProbes(0L)

        override fun activeRttNanos() = 20 * MS

        override fun peerTerms() = PeerTerms(PeerMigrationPermission.Permitted, Span(25 * MS))

        override fun nextPacket() = next

        override fun answeredTo() = answered
    }

    private class Rig {
        val facts = Facts()
        val standby = ScriptedStandby()
        val target = Target(standby.source)
        val silence = PathSilence(facts, SilenceRule(Silence.On, Span(60 * SECOND), target.cell, AS_MEANT))
        var now = SECOND

        init {
            silence.baseline()
        }

        /** The app hands data to a path that answers nothing, until the watch says the path is silent; [sent] packets were sent by then. */
        fun goesSilent(sent: Long) {
            facts.next = sent
            silence.handed(Nanos(now), data = 1, pings = 0)
            while (silence.now() !is PathNews.Silent) {
                silence.verdict(Nanos(now))
                silence.unreached(Nanos(now), Acks.OfThePath)
                if (silence.now() is PathNews.Silent) break
                val sink = WakeSink()
                silence.offerWake(sink, readers = 0)
                check(sink.state() == WakeState.Asked) { "no wake is asked for" }
                now = maxOf(now + 1, sink.earliest().value)
            }
        }

        /** A datagram arrives that acknowledges every packet below [to]: quiche has read it when the watch is told. */
        fun acknowledges(to: Long) {
            now += 100 * MS
            facts.answered = to
            silence.answered(Nanos(now))
            silence.read(Acks.OfThePath)
        }
    }

    /** What the feed does for one wake: it asks for the radio if the path stopped, then settles what is held. */
    private fun feedLooks(
        watch: StandbyWatch,
        target: Target,
    ) {
        val look = target.look()
        watch.take(DefaultRoute.Link)
        watch.reach(look.told, look.carried, DefaultRoute.Link, STANDBY_WIFI)
        watch.settle(look, DefaultRoute.Link, STANDBY_WIFI)
    }

    @Test
    fun anAcknowledgementOfWhatWasSentBeforeThePathStoppedKeepsTheClaimedRadio() =
        recordedBlocking {
            val rig = Rig()
            val watch = StandbyWatch(rig.target, FeedTimer.OnClock(StillClock), this, testChoice()) {}
            rig.goesSilent(sent = NEXT)
            feedLooks(watch, rig.target)
            assertEquals(1, rig.standby.holds, "precondition: the radio was claimed for the silent path")
            // The queue on the way empties: the peer acknowledges packets up to 900 of the 1 000 sent; nothing sent since is answered.
            rig.acknowledges(to = NEXT - 100)
            assertTrue(rig.silence.now() is PathNews.Answering, "precondition: the watch heard the path")
            feedLooks(watch, rig.target)
            assertEquals(
                0,
                rig.standby.releases,
                "the radio was given back for an acknowledgement of what was sent before the path stopped",
            )
            // The control: the next answer is to a packet sent after the path stopped.
            rig.acknowledges(to = NEXT + 1)
            feedLooks(watch, rig.target)
            assertEquals(1, rig.standby.releases, "the radio was kept though the default path answers what was sent since")
            watch.release()
        }

    private class Target(
        source: StandbySource.Claimable,
    ) : FeedTarget {
        val cell = PathNewsCell()
        override val standby: StandbyDoor = StandbyDoor.Open(StandbyAsks(cell.wake, StandbyLink.OnDemand), source)
        override val spread = AS_MEANT
        override val around = QUIC_AROUND_VPN
        override val into = IntoVpn.WhenBetter
        override val news: PathNewsCell get() = cell
        override val carried = CarriedCell(cell.wake, Carried(SocketTicket.FIRST, KEY, STANDBY_WIFI))

        override fun network(change: NetworkChange) = Unit

        override fun migrate(
            bind: PeerKey,
            prior: RttPrior,
            network: NetworkId,
            named: NetworkId,
            need: Need,
        ) = Unit

        override fun stays(
            ticket: SocketTicket,
            bind: PeerKey,
            prior: RttPrior,
            network: NetworkId,
            named: NetworkId,
        ) = Unit

        override fun rehome(
            ticket: SocketTicket,
            network: NetworkId,
            telling: Telling,
        ) = Unit

        override fun reopen(
            bind: PeerKey,
            prior: RttPrior,
            network: NetworkId,
        ) = Unit

        override fun rebind(
            bind: PeerKey,
            prior: RttPrior,
            network: NetworkId,
            pin: SocketPin,
            next: NextRung,
        ) = Unit
    }

    private companion object {
        const val MS = 1_000_000L
        const val SECOND = 1_000 * MS

        /** Packets sent when the path stopped answering. */
        const val NEXT = 1_000L
        val KEY = PeerKey.v4(4433, 0x7F000001L)
    }
}

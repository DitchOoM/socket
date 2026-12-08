package com.ditchoom.socket.quic.core.edge

import com.ditchoom.socket.quic.PathKey
import com.ditchoom.socket.quic.StandbyLink
import com.ditchoom.socket.quic.core.conn.Carried
import com.ditchoom.socket.quic.core.conn.CarriedCell
import com.ditchoom.socket.quic.core.conn.NetworkChange
import com.ditchoom.socket.quic.core.path.Need
import com.ditchoom.socket.quic.core.path.NextRung
import com.ditchoom.socket.quic.core.path.PathNewsCell
import com.ditchoom.socket.quic.core.time.RttPrior
import com.ditchoom.socket.quic.core.udp.SocketPin
import com.ditchoom.socket.quic.core.udp.SocketTicket
import com.ditchoom.socket.testkit.flight.recordedBlocking
import com.ditchoom.socket.transport.NetworkId
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * A hold the caller lets go is released only once its connection's loop has given up every move onto it and no socket
 * pinned to it is left, carrying or landing: what the feed reads before the loop took the let-go says nothing of a
 * move quiche migrated that the loop has yet to promote. Released once, however the feed ends.
 */
class StandbyReleaseTests {
    @Test
    fun aLetGoIsNotReleasedBeforeTheLoopTookItNorWhileAPinnedSocketLands() =
        recordedBlocking {
            val standby = ScriptedStandby().apply { attach() }
            val target = Target(StandbyDoor.Open(StandbyAsks(news.wake, StandbyLink.KeepCellularReady), standby.source))
            val watch = StandbyWatch(target.standby, FeedTimer.Monotonic)
            watch.take(this, target) {}
            assertEquals(1, standby.holds, "precondition: the hold was taken")
            (target.standby as StandbyDoor.Open).asks.ask(StandbyLink.OnDemand)
            // quiche migrated onto the standby link's socket, and the loop has not yet promoted it: the default route carries.
            watch.take(this, target) {}
            watch.settle(target.carried.read())
            assertEquals(1, target.unpins, "precondition: the let-go was handed to the loop")
            assertEquals(0, standby.releases, "released before the loop took the let-go, a pinned socket landing")
            target.loopTookTheLetGo(landing = true)
            watch.settle(target.carried.read())
            assertEquals(0, standby.releases, "released while a socket pinned to the standby link was landing")
            target.landingPromoted()
            watch.settle(target.carried.read())
            assertEquals(0, standby.releases, "released while the standby link's socket carried")
            target.backOnTheDefaultRoute()
            watch.settle(target.carried.read())
            assertEquals(1, standby.releases, "the hold was not released once nothing pinned to it was left")
            watch.release()
            assertEquals(1, standby.releases, "the hold was released twice")
        }

    @Test
    fun aLetGoWithNothingPinnedIsReleasedOnceTheLoopTookIt() =
        recordedBlocking {
            val standby = ScriptedStandby().apply { attach() }
            val target = Target(StandbyDoor.Open(StandbyAsks(news.wake, StandbyLink.KeepCellularReady), standby.source))
            val watch = StandbyWatch(target.standby, FeedTimer.Monotonic)
            watch.take(this, target) {}
            (target.standby as StandbyDoor.Open).asks.ask(StandbyLink.OnDemand)
            watch.take(this, target) {}
            watch.settle(target.carried.read())
            assertEquals(0, standby.releases, "released before the loop took the let-go")
            target.loopTookTheLetGo(landing = false)
            watch.settle(target.carried.read())
            assertEquals(1, standby.releases, "a let-go the loop took, nothing pinned, was not released")
            watch.release()
            assertEquals(1, standby.releases, "the hold was released twice")
        }

    private class Target(
        override val standby: StandbyDoor,
    ) : FeedTarget {
        override val news = PathNewsCell()
        override val carried = CarriedCell(news.wake, Carried(SocketTicket.FIRST, KEY, STANDBY_WIFI))
        var unpins = 0

        override fun unpinned() {
            unpins++
        }

        /** The loop ran the let-go: a socket pinned to the standby link stays beside the carrying one while it [landing]s. */
        fun loopTookTheLetGo(landing: Boolean) {
            carried.unpinned()
            if (landing) carried.carries(SocketTicket.FIRST, KEY, STANDBY_WIFI, SocketPin.Default, PINNED)
        }

        fun landingPromoted() = carried.carries(SocketTicket(2), KEY, STANDBY_CELLULAR, PINNED, SocketPin.Default)

        fun backOnTheDefaultRoute() = carried.carries(SocketTicket(3), KEY, STANDBY_WIFI, SocketPin.Default, SocketPin.Default)

        override fun network(change: NetworkChange) = Unit

        override fun migrate(
            bind: PathKey,
            prior: RttPrior,
            network: NetworkId,
            named: NetworkId,
            need: Need,
        ) = Unit

        override fun rehome(
            ticket: SocketTicket,
            network: NetworkId,
        ) = Unit

        override fun rebind(
            bind: PathKey,
            prior: RttPrior,
            network: NetworkId,
            pin: SocketPin,
            next: NextRung,
        ) = Unit
    }

    private companion object {
        val news = PathNewsCell()
        val KEY = PathKey(4, 4433, 0L, 0x7F000001L)
        val PINNED =
            SocketPin.Network(
                STANDBY_CELLULAR,
                com.ditchoom.socket.quic.core.udp.PinHandle.Channel {
                    com.ditchoom.socket.quic.core.udp.Pinning.Pinned
                },
            )
    }
}

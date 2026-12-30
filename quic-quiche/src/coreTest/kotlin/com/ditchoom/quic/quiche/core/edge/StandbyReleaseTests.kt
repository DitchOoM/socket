package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.network.NetworkId
import com.ditchoom.network.StandbyLink
import com.ditchoom.quic.quiche.RouteSource
import com.ditchoom.quic.quiche.core.conn.Carried
import com.ditchoom.quic.quiche.core.conn.CarriedCell
import com.ditchoom.quic.quiche.core.loop.Telling
import com.ditchoom.quic.quiche.core.path.Leave
import com.ditchoom.quic.quiche.core.path.Need
import com.ditchoom.quic.quiche.core.path.NetworkChange
import com.ditchoom.quic.quiche.core.path.NextRung
import com.ditchoom.quic.quiche.core.path.PathNews
import com.ditchoom.quic.quiche.core.path.PathNewsCell
import com.ditchoom.quic.quiche.core.testing.AS_MEANT
import com.ditchoom.quic.quiche.core.testing.StillClock
import com.ditchoom.quic.quiche.core.testing.testPin
import com.ditchoom.quic.quiche.core.time.RttPrior
import com.ditchoom.quic.quiche.core.udp.SocketPin
import com.ditchoom.quic.quiche.core.udp.SocketTicket
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.testkit.flight.recordedTest
import com.ditchoom.transport.network.DefaultRoute
import com.ditchoom.transport.network.IntoVpn
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.test.runCurrent
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * A hold the caller lets go is released only once its connection's loop has given up every move onto it and no socket
 * pinned to it is left, carrying or landing: what the feed reads before the loop took the let-go says nothing of a
 * move quiche migrated that the loop has yet to promote. Released once, however the feed ends.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class StandbyReleaseTests {
    @Test
    fun aLetGoIsNotReleasedBeforeTheLoopTookItNorWhileAPinnedSocketLands() =
        recordedBlocking {
            val standby = ScriptedStandby().apply { attach() }
            val target = Target(StandbyDoor.Open(StandbyAsks(news.wake, StandbyLink.KeepReady), standby.source))
            val watch = StandbyWatch(target, FeedTimer.OnClock(StillClock), this, testChoice()) {}
            watch.take(DefaultRoute.Link)
            assertEquals(1, standby.holds, "precondition: the hold was taken")
            (target.standby as StandbyDoor.Open).asks.ask(StandbyLink.OnDemand)
            // quiche migrated onto the standby link's socket, and the loop has not yet promoted it: the default route carries.
            watch.take(DefaultRoute.Link)
            watch.settle(target.look(), DefaultRoute.Link, STANDBY_WIFI)
            assertEquals(1, target.unpins, "precondition: the let-go was handed to the loop")
            assertEquals(0, standby.releases, "released before the loop took the let-go, a pinned socket landing")
            target.loopTookTheLetGo(landing = true)
            watch.settle(target.look(), DefaultRoute.Link, STANDBY_WIFI)
            assertEquals(0, standby.releases, "released while a socket pinned to the standby link was landing")
            target.landingPromoted()
            watch.settle(target.look(), DefaultRoute.Link, STANDBY_WIFI)
            assertEquals(0, standby.releases, "released while the standby link's socket carried")
            target.backOnTheDefaultRoute()
            watch.settle(target.look(), DefaultRoute.Link, STANDBY_WIFI)
            assertEquals(1, standby.releases, "the hold was not released once nothing pinned to it was left")
            watch.release()
            assertEquals(1, standby.releases, "the hold was released twice")
        }

    @Test
    fun aLetGoWithNothingPinnedIsReleasedOnceTheLoopTookIt() =
        recordedBlocking {
            val standby = ScriptedStandby().apply { attach() }
            val target = Target(StandbyDoor.Open(StandbyAsks(news.wake, StandbyLink.KeepReady), standby.source))
            val watch = StandbyWatch(target, FeedTimer.OnClock(StillClock), this, testChoice()) {}
            watch.take(DefaultRoute.Link)
            (target.standby as StandbyDoor.Open).asks.ask(StandbyLink.OnDemand)
            watch.take(DefaultRoute.Link)
            watch.settle(target.look(), DefaultRoute.Link, STANDBY_WIFI)
            assertEquals(0, standby.releases, "released before the loop took the let-go")
            target.loopTookTheLetGo(landing = false)
            watch.settle(target.look(), DefaultRoute.Link, STANDBY_WIFI)
            assertEquals(1, standby.releases, "a let-go the loop took, nothing pinned, was not released")
            watch.release()
            assertEquals(1, standby.releases, "the hold was released twice")
        }

    /**
     * A move onto the claimed radio that lands between the feed's two reads: the path answers because the radio carries it.
     * Read in the wrong order that is a path that answers on the default route, and the radio would be let go under it.
     */
    @Test
    fun aMoveThatLandsBetweenTheFeedsReadsKeepsItsRadio() =
        recordedTest {
            val standby = ScriptedStandby()
            lateinit var target: Target
            // Lands at the first look at the news after one at the socket, once armed.
            var lands = Lands.NotYet
            target =
                Target(StandbyDoor.Open(StandbyAsks(news.wake, StandbyLink.OnDemand), standby.source)) { read ->
                    when {
                        lands == Lands.Armed && read == Read.Socket -> lands = Lands.AtTheNextNews
                        lands == Lands.AtTheNextNews && read == Read.News -> {
                            lands = Lands.Landed
                            target.landingPromoted()
                            target.cell.tell(PathNews.Answering, Leave.Impossible)
                        }
                    }
                }
            val monitor = ScriptedMonitor(STANDBY_WIFI)
            val feed =
                feedNetwork(monitor, target, {
                    RouteSource.PlatformAssigned
                }, OnMove.Migrate, monitor.heardSoFar(), coroutineContext.minusKey(Job), FeedTimer.OnClock(StillClock)) { KEY }
            target.cell.tell(PathNews.Silent, Leave.Possible)
            runCurrent()
            assertEquals(1, standby.holds, "precondition: the radio was claimed")
            lands = Lands.Armed
            target.cell.wake.poke()
            runCurrent()
            assertEquals(Lands.Landed, lands, "precondition: the move landed between two reads")
            assertEquals(0, standby.releases, "the radio that carries was let go")
            feed.cancel()
        }

    /**
     * The silent default route is given a fresh port, or taken back after a move that failed: until the peer is heard on it, it does not
     * answer, and the radio claimed for its silence is kept.
     */
    @Test
    fun aDefaultRouteNotHeardYetKeepsTheClaimedRadio() =
        recordedTest {
            val standby = ScriptedStandby()
            val target = Target(StandbyDoor.Open(StandbyAsks(news.wake, StandbyLink.OnDemand), standby.source))
            val monitor = ScriptedMonitor(STANDBY_WIFI)
            val feed =
                feedNetwork(monitor, target, {
                    RouteSource.PlatformAssigned
                }, OnMove.Migrate, monitor.heardSoFar(), coroutineContext.minusKey(Job), FeedTimer.OnClock(StillClock)) { KEY }
            target.cell.tell(PathNews.Silent, Leave.Possible)
            runCurrent()
            assertEquals(1, standby.holds, "precondition: the radio was claimed")
            target.cell.tell(PathNews.Unheard, Leave.Impossible)
            target.cell.wake.poke()
            runCurrent()
            assertEquals(0, standby.releases, "let go for a path nobody was heard on")
            target.cell.tell(PathNews.Answering, Leave.Impossible)
            runCurrent()
            assertEquals(1, standby.releases, "kept though the default route answers")
            feed.cancel()
        }

    /**
     * A path is opened ahead only where the caller keeps the radio ready. One claimed for a silent path is there for the move alone: a
     * path opened ahead on it would cost the user's mobile data for nothing.
     */
    @Test
    fun onlyARadioKeptReadyHasAPathOpenedAhead() {
        for ((link, opened) in listOf(StandbyLink.OnDemand to 0, StandbyLink.OnDemandNotRoaming to 0, StandbyLink.KeepReady to 1)) {
            recordedTest {
                val standby = ScriptedStandby().apply { attach() }
                val target = Target(StandbyDoor.Open(StandbyAsks(news.wake, link), standby.source))
                val monitor = ScriptedMonitor(STANDBY_WIFI)
                val feed =
                    feedNetwork(monitor, target, {
                        RouteSource.PlatformAssigned
                    }, OnMove.Migrate, monitor.heardSoFar(), coroutineContext.minusKey(Job), FeedTimer.OnClock(StillClock)) { KEY }
                target.cell.tell(PathNews.Silent, Leave.Possible)
                runCurrent()
                target.cell.tell(PathNews.Unheard, Leave.Impossible)
                target.cell.wake.poke()
                runCurrent()
                assertEquals(1, standby.holds, "precondition: the radio is held under $link")
                assertEquals(0, standby.releases, "precondition: and stays attached")
                assertEquals(opened, target.aheads, "paths opened ahead under $link")
                feed.cancel()
            }
        }
    }

    private enum class Lands { NotYet, Armed, AtTheNextNews, Landed }

    private enum class Read { News, Socket }

    private class Target(
        override val standby: StandbyDoor,
        private val before: (Read) -> Unit = {},
    ) : FeedTarget {
        override val spread = AS_MEANT
        override val around = QUIC_AROUND_VPN
        override val into = IntoVpn.WhenBetter
        val cell = PathNewsCell()
        override val news: PathNewsCell
            get() {
                before(Read.News)
                return cell
            }
        private val socket = CarriedCell(cell.wake, Carried(SocketTicket.FIRST, KEY, STANDBY_WIFI))
        override val carried: CarriedCell
            get() {
                before(Read.Socket)
                return socket
            }
        var unpins = 0
        var aheads = 0

        override fun ahead(
            bind: PeerKey,
            prior: RttPrior,
            pin: SocketPin.Network,
        ) {
            aheads++
        }

        override fun unpinned() {
            unpins++
        }

        /** The loop ran the let-go: a socket pinned to the standby link stays beside the carrying one while it [landing]s. */
        fun loopTookTheLetGo(landing: Boolean) {
            socket.unpinned()
            if (landing) socket.carries(SocketTicket.FIRST, KEY, STANDBY_WIFI, SocketPin.Default, PINNED)
        }

        fun landingPromoted() = socket.carries(SocketTicket(2), KEY, STANDBY_CELLULAR, PINNED, SocketPin.Default)

        fun backOnTheDefaultRoute() = socket.carries(SocketTicket(3), KEY, STANDBY_WIFI, SocketPin.Default, SocketPin.Default)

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
        val news = PathNewsCell()
        val KEY = PeerKey.v4(4433, 0x7F000001L)
        val PINNED =
            SocketPin.Network(
                STANDBY_CELLULAR,
                testPin(),
            )
    }
}

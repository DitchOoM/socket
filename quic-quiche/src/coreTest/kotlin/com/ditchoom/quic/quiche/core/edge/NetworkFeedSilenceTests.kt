package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.network.InternetAccess
import com.ditchoom.network.NetworkId
import com.ditchoom.network.NetworkKind
import com.ditchoom.network.NetworkMonitor
import com.ditchoom.network.NetworkState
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
import com.ditchoom.quic.quiche.core.time.RttPrior
import com.ditchoom.quic.quiche.core.udp.SocketPin
import com.ditchoom.quic.quiche.core.udp.SocketTicket
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.transport.network.IntoVpn
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.yield
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The network feed between a connection's cells and a scripted monitor, on the test's own thread: what it asks of the
 * connection for each silence the connection declares, and for a monitor reading after an ask the connection did not
 * act on.
 */
class NetworkFeedSilenceTests {
    /**
     * Each declaration of silence is one rebind, an answering path none, and a declaration made while the feed was busy
     * counts too: Silent, Answering, Silent before the feed runs is a second silence, not the first one seen again.
     */
    @Test
    fun eachDeclaredSilenceIsOneRebindEvenWhileTheFeedIsBusy() =
        feeding { target ->
            target.news.tell(PathNews.Answering, Leave.Possible)
            settle()
            assertEquals(0, target.rebinds.size, "an answering path asked for a rebind")
            repeat(3) {
                target.news.tell(PathNews.Silent, Leave.Possible)
                settle()
                target.news.tell(PathNews.Answering, Leave.Possible)
                settle()
            }
            assertEquals(3, target.rebinds.size, "three silences with the feed free")
            target.news.tell(PathNews.Silent, Leave.Possible)
            target.news.tell(PathNews.Answering, Leave.Possible)
            target.news.tell(PathNews.Silent, Leave.Possible)
            settle()
            assertEquals(4, target.rebinds.size, "a silence declared while the feed was busy was lost")
            target.news.wake.poke()
            settle()
            assertEquals(4, target.rebinds.size, "a wake for something else asked again for the same silence")
        }

    /**
     * A rebind toward cellular's address that the connection never landed leaves the socket where it was, as the loop
     * publishes it (nothing is written here): the monitor then naming cellular, its route from that address, is a
     * migration, never a reopen the platform would refuse.
     */
    @Test
    fun aReadingAfterARebindTheConnectionDidNotTakeMigratesAndNeverReopens() =
        feeding(route = RouteSource.Resolved(CELLULAR_ADDRESS)) { target ->
            target.news.tell(PathNews.Silent, Leave.Possible)
            settle()
            assertEquals(listOf(CELLULAR_KEY), target.rebinds)
            target.news.tell(PathNews.Answering, Leave.Possible)
            monitor.state.value = NetworkState.Routable(CELLULAR, InternetAccess.Unobserved)
            settle()
            assertEquals(listOf(CELLULAR_KEY), target.migrates, "the handoff was swallowed")
            assertEquals(0, target.rehomes, "the Wi-Fi socket was reopened on cellular")
        }

    /**
     * A roam: Wi-Fi is offline for a moment, the path is declared silent meanwhile, and the same network comes back.
     * The silence the watch could not act on while offline is asked about once the network is back: the connection
     * declares a run silent only once, so a silence dropped there would leave it on a dead 5-tuple until its idle end.
     */
    @Test
    fun aSilenceDeclaredWhileOfflineIsAskedAboutOnceTheNetworkIsBack() =
        feeding { target ->
            monitor.state.value = NetworkState.Offline
            settle()
            target.news.tell(PathNews.Silent, Leave.Possible)
            settle()
            assertEquals(0, target.rebinds.size, "a rebind asked with no network")
            monitor.state.value = NetworkState.Routable(WIFI, InternetAccess.Unobserved)
            settle()
            assertEquals(listOf(WIFI_KEY), target.rebinds, "the silence declared while offline was dropped")
            assertEquals(listOf(NetworkChange.Gone, NetworkChange.Usable), target.changes)
        }

    /**
     * Wi-Fi is offline for a moment, the path is declared silent meanwhile, and another network comes back with the
     * same address: the socket is reopened there on its port, which answers that silence, so no fresh port is asked for
     * it. A silence declared after the reopen is the reopened socket's, and is asked about.
     */
    @Test
    fun aSilenceDeclaredWhileOfflineIsAnsweredByTheReopenOnANewNetworkWithTheSameAddress() =
        feeding { target ->
            monitor.state.value = NetworkState.Offline
            settle()
            target.news.tell(PathNews.Silent, Leave.Possible)
            settle()
            monitor.state.value = NetworkState.Routable(WIFI_AFTER, InternetAccess.Unobserved)
            settle()
            assertEquals(1, target.rehomes, "the socket was not reopened on the new network")
            assertEquals(0, target.rebinds.size, "a fresh port was asked beside the reopen")
            target.news.tell(PathNews.Answering, Leave.Possible)
            target.news.tell(PathNews.Silent, Leave.Possible)
            settle()
            assertEquals(listOf(WIFI_KEY), target.rebinds, "the reopened socket's own silence was dropped")
        }

    /**
     * A socket on no named network takes the first one named without a reopen, so a silence declared before then is
     * still that socket's, and is asked about.
     */
    @Test
    fun aSilenceOfASocketThatClaimsTheFirstNetworkNamedIsAskedAbout() =
        feeding { target ->
            target.carried.carries(SocketTicket.FIRST, WIFI_KEY, NetworkId.Unidentified, SocketPin.Default, SocketPin.Default)
            monitor.state.value = NetworkState.Offline
            settle()
            target.news.tell(PathNews.Silent, Leave.Possible)
            settle()
            monitor.state.value = NetworkState.Routable(WIFI, InternetAccess.Unobserved)
            settle()
            assertEquals(1, target.rehomes, "the loop was not asked to take the network named")
            assertEquals(listOf(WIFI_KEY), target.rebinds, "the silence was dropped though nothing was reopened")
        }

    /**
     * The monitor named its first network between the connect's look at it and the feed's: the socket was opened on it, so it takes the
     * name at once. Taken only at the next reading, the next network's name would be given to the socket left on this one, and nothing
     * would move until the path had been silent for seconds.
     */
    @Test
    fun aNetworkFirstNamedDuringTheConnectIsTheSocketsAndTheNextOneIsMovedTo() =
        feeding(openedOn = NetworkId.Unidentified) { target ->
            assertEquals(1, target.rehomes, "the socket was not given the network named while it was being connected")
            target.carried.carries(SocketTicket.FIRST, WIFI_KEY, WIFI, SocketPin.Default, SocketPin.Default)
            monitor.state.value = NetworkState.Routable(CELLULAR, InternetAccess.Unobserved)
            settle()
            assertEquals(1, target.reopens, "the connection was not asked to move to the next network")
        }

    /** The network changed between the connect's look at the monitor and the feed's: that is news, with the address the same or not. */
    @Test
    fun aNetworkThatChangedDuringTheConnectIsMovedTo() {
        feeding(openedOn = CELLULAR) { target -> assertEquals(1, target.reopens, "the change was swallowed") }
        feeding(route = RouteSource.Resolved(CELLULAR_ADDRESS), openedOn = CELLULAR) { target ->
            assertEquals(listOf(CELLULAR_KEY), target.migrates, "the change was swallowed")
        }
    }

    /**
     * A connection to this host: nothing the platform says of its networks asks anything of it, and it is never told that they went. Its own
     * silences are asked about as any connection's, offline too: a fresh port on the address it has, with no question of the route.
     */
    @Test
    fun aConnectionToThisHostHearsNoNetworksAndIsGivenAFreshPortForEachSilence() {
        var questions = 0
        feeding(on = OpenedOn.ThisHost, asked = { questions++ }) { target ->
            monitor.state.value = NetworkState.Routable(CELLULAR, InternetAccess.Unobserved)
            settle()
            monitor.state.value = NetworkState.Offline
            settle()
            assertEquals(0, target.rehomes + target.reopens + target.stays + target.migrates.size + target.rebinds.size)
            target.news.tell(PathNews.Late, Leave.Possible)
            settle()
            assertEquals(0, target.rebinds.size, "an answer that is only late asked for a port")
            repeat(2) {
                target.news.tell(PathNews.Silent, Leave.Possible)
                settle()
                target.news.wake.poke()
                settle()
                target.news.tell(PathNews.Answering, Leave.Possible)
                settle()
            }
            assertEquals(listOf(WIFI_KEY, WIFI_KEY), target.rebinds, "one fresh port for each silence, on the socket's address")
            assertEquals(emptyList(), target.changes, "it was told of a network")
        }
        assertEquals(0, questions, "questions of the route")
    }

    /** A reading and the silence it finds are one question: the answer to the first is the answer to the second. */
    @Test
    fun aReadingThatFindsThePathSilentAsksForTheRouteOnce() {
        var questions = 0
        feeding(asked = { questions++ }) { target ->
            monitor.state.value = NetworkState.Offline
            settle()
            target.news.tell(PathNews.Silent, Leave.Possible)
            settle()
            val before = questions
            monitor.state.value = NetworkState.Routable(WIFI, InternetAccess.Unobserved)
            settle()
            assertEquals(1, target.rebinds.size)
            assertEquals(before + 1, questions)
        }
    }

    /** What the monitor says as the feed starts is where the socket was opened: nothing is asked. */
    @Test
    fun aNetworkThatIsStillTheOneTheSocketWasOpenedOnAsksNothing() =
        feeding { target ->
            assertEquals(0, target.rehomes + target.reopens + target.migrates.size)
            assertEquals(emptyList(), target.changes)
        }

    private class Monitor : NetworkMonitor {
        override val state = MutableStateFlow<NetworkState>(NetworkState.Routable(WIFI, InternetAccess.Unobserved))

        override fun close() = Unit
    }

    private class Target(
        openedOn: NetworkId,
    ) : FeedTarget {
        override val spread = AS_MEANT
        override val around = QUIC_AROUND_VPN
        override val into = IntoVpn.WhenBetter
        override val news = PathNewsCell()
        override val carried = CarriedCell(news.wake, Carried(SocketTicket.FIRST, WIFI_KEY, openedOn))
        val rebinds = ArrayList<PeerKey>()
        val migrates = ArrayList<PeerKey>()
        var rehomes = 0
        var stays = 0
        var reopens = 0
        val changes = ArrayList<NetworkChange>()

        override fun network(change: NetworkChange) {
            changes += change
        }

        override fun migrate(
            bind: PeerKey,
            prior: RttPrior,
            network: NetworkId,
            named: NetworkId,
            need: Need,
        ) {
            migrates += bind
        }

        override fun stays(
            ticket: SocketTicket,
            bind: PeerKey,
            prior: RttPrior,
            network: NetworkId,
            named: NetworkId,
        ) {
            stays++
        }

        override fun rehome(
            ticket: SocketTicket,
            network: NetworkId,
            telling: Telling,
        ) {
            rehomes++
        }

        override fun reopen(
            bind: PeerKey,
            prior: RttPrior,
            network: NetworkId,
        ) {
            reopens++
        }

        override fun rebind(
            bind: PeerKey,
            prior: RttPrior,
            network: NetworkId,
            pin: SocketPin,
            next: NextRung,
        ) {
            rebinds += bind
        }
    }

    private class Feeding(
        val monitor: Monitor,
    ) {
        suspend fun settle() = repeat(YIELDS) { yield() }
    }

    private fun feeding(
        route: RouteSource = RouteSource.Resolved(WIFI_ADDRESS),
        openedOn: NetworkId = WIFI,
        on: OpenedOn = OpenedOn.Unknown,
        asked: () -> Unit = {},
        body: suspend Feeding.(Target) -> Unit,
    ) = recordedBlocking {
        val monitor = Monitor()
        val target = Target(openedOn)
        val scope = CoroutineScope(coroutineContext.minusKey(Job))
        scope.feedClient(
            on,
            monitor,
            target,
            { route.also { asked() } },
            OnMove.Migrate,
            monitor.heardSoFar(),
            coroutineContext.minusKey(Job),
            FeedTimer.OnClock(StillClock),
        ) { host ->
            if (host == CELLULAR_ADDRESS) CELLULAR_KEY else WIFI_KEY
        }
        try {
            val feeding = Feeding(monitor)
            feeding.settle()
            feeding.body(target)
        } finally {
            scope.cancel()
        }
    }

    private companion object {
        const val YIELDS = 20
        const val WIFI_ADDRESS = "192.0.2.10"
        const val CELLULAR_ADDRESS = "198.51.100.20"
        val WIFI = NetworkId.Link(NetworkKind.Wifi, 1L)
        val WIFI_AFTER = NetworkId.Link(NetworkKind.Wifi, 3L)
        val CELLULAR = NetworkId.Link(NetworkKind.Cellular, 2L)
        val WIFI_KEY = PeerKey.v4(0, 0xC000020AL)
        val CELLULAR_KEY = PeerKey.v4(0, 0xC6336414L)
    }
}

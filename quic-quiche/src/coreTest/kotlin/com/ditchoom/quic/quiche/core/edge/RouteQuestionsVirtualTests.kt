@file:OptIn(ExperimentalDatagramApi::class, InternalQuicApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.address.Host
import com.ditchoom.address.Port
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.outcome.getOrElse
import com.ditchoom.quic.InternalQuicApi
import com.ditchoom.quic.quiche.LocalEndpointSupport
import com.ditchoom.quic.quiche.PathKey
import com.ditchoom.quic.quiche.RouteSource
import com.ditchoom.quic.quiche.UdpSocketChannelFactory
import com.ditchoom.quic.quiche.core.testing.pathKeyOf
import com.ditchoom.quic.quiche.hostSockAddrLayout
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.transport.ExperimentalDatagramApi
import com.ditchoom.udp.SocketAddressCodec
import com.ditchoom.udp.UdpSocket
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

/**
 * How often connects ask where their route leaves from, and what sockets that costs, on the core's own parts and virtual time: for a monitor
 * that is steady, one that names no network, and one that speaks while the sockets are opened, as the monitor of a busy host does.
 */
class RouteQuestionsVirtualTests {
    /** What the platform does while each connect opens its socket. It has named its network before, but for [NamesNone]. */
    private enum class Platform(
        val start: FirstName,
        val words: Int,
    ) {
        Steady(FirstName.Named, 0),
        NamesNone(FirstName.NotYetNamed, 0),
        SpeaksOnce(FirstName.Named, 1),
        SpeaksTwice(FirstName.Named, 2),
    }

    /** What a row of connects cost. */
    private data class Cost(
        val questions: Int,
        val secondSockets: Int,
    )

    @Test
    fun oneConnectAsksOnceAndOnceMoreOnlyIfThePlatformSpokeWhileItOpenedItsSocket() {
        assertEquals(Cost(1, 0), oneAfterAnother(1, Platform.Steady))
        assertEquals(Cost(1, 0), oneAfterAnother(1, Platform.NamesNone))
        assertEquals(Cost(2, 0), oneAfterAnother(1, Platform.SpeaksOnce))
        assertEquals(Cost(2, 0), oneAfterAnother(1, Platform.SpeaksTwice))
    }

    @Test
    fun twoInARowAskAsOneDoesEach() {
        assertEquals(Cost(2, 0), oneAfterAnother(2, Platform.Steady))
        assertEquals(Cost(2, 0), oneAfterAnother(2, Platform.NamesNone))
        assertEquals(Cost(4, 0), oneAfterAnother(2, Platform.SpeaksOnce))
        assertEquals(Cost(4, 0), oneAfterAnother(2, Platform.SpeaksTwice))
    }

    @Test
    fun aStormAsksAsOneConnectDoes() {
        assertEquals(Cost(1, 0), storm(Platform.Steady))
        assertEquals(Cost(1, 0), storm(Platform.NamesNone))
        assertEquals(Cost(2, 0), storm(Platform.SpeaksOnce))
        assertEquals(Cost(2, 0), storm(Platform.SpeaksTwice))
    }

    @Test
    fun aConnectToThisHostNeverAsksAgain() {
        for (platform in Platform.entries) {
            assertEquals(Cost(1, 0), oneAfterAnother(1, platform, LOOPBACK), "$platform, one")
            assertEquals(Cost(2, 0), oneAfterAnother(2, platform, LOOPBACK), "$platform, two")
            assertEquals(Cost(1, 0), storm(platform, LOOPBACK), "$platform, a storm")
        }
    }

    /** A platform that reports its links' addresses says which network the socket is on: the words change nothing. */
    @Test
    fun aSocketWhoseAddressSaysItsNetworkAsksNothingMore() =
        assertEquals(Cost(1, 0), oneAfterAnother(1, Platform.SpeaksOnce, links = LinkReports.Reported))

    /** The network changes under a herd that is connected: each opens the one socket it moves to, and one question serves them all. */
    @Test
    fun aChangeOfTheNetworkUnderAHerdIsOneQuestion() {
        val change = listOf(SaidAt(Says.BNewAddress, ConnectStep.LongAfter))
        assertEquals(Cost(1 + 1, STORM), storm(Platform.Steady, then = change))
        assertEquals(Cost(1, 0), storm(Platform.Steady, LOOPBACK, then = change))
    }

    /** A connect's probe that is still out holds up no feed: its question goes its own way. */
    @Test
    fun aFeedsQuestionWaitsForNoConnectsProbe() =
        recordedBlocking<Unit> {
            val answers = RouteAnswers()
            val route = routeTo(PEER)
            val device = WalkedDevice(FirstName.Named, LinkReports.NotReported, WalkAddress.First)
            val out = CompletableDeferred<Unit>()
            val probe: suspend (UdpSocketChannelFactory) -> RouteSource = { device.route() }
            val slow = RouteAsk(device, { device.route().also { _ -> out.await() } })
            val connecting = async(start = CoroutineStart.UNDISPATCHED) { answers.routeFor(PEER, route, slow) }
            assertEquals(device.route(), answers.routeFor(PEER, route, RouteAsk(device, probe, RouteTurn.next())))
            assertFalse(connecting.isCompleted, "the connect's probe was still out")
            out.complete(Unit)
            connecting.await()
        }

    /** The same over the real cores of a client and a server: a word of the platform costs no socket, and nothing at all to this host. */
    @Test
    fun aWordOfThePlatformDuringTheConnectCostsAConnectionToThisHostNothing() {
        fun came(
            reach: PeerReach,
            vararg said: SaidAt,
        ): Came =
            NetworkOrdersPair(PairConnect.Plain).connect(checkNotNull(open(said.toList(), FirstName.Named, LinkReports.NotReported, reach)))
        val word = SaidAt(Says.A, ConnectStep.AfterTheSocket)
        val steady = came(PeerReach.OverANetwork)
        val spoke = came(PeerReach.OverANetwork, word)
        val here = came(PeerReach.ThisHost, word)
        assertEquals(listOf(0, 1, 0), listOf(steady, spoke, here).map { it.questions }, "questions after the connect's own")
        assertEquals(listOf(0, 0, 0), listOf(steady, spoke, here).map { it.sockets }, "second sockets")
        assertEquals(steady.datagrams, here.datagrams, "datagrams of a connection to this host")
        assertEquals(steady.datagrams + WORD_PROBES, spoke.datagrams, "datagrams with a word of the platform during the connect")
    }

    /** [count] connects to [peer], each made once the one before it is up. */
    private fun oneAfterAnother(
        count: Int,
        platform: Platform,
        peer: PathKey = PEER,
        links: LinkReports = LinkReports.NotReported,
    ): Cost =
        asking(platform, peer, links) {
            repeat(count) { finish(listOf(begin(ask(), emptyList()))) }
        }

    /** [STORM] connects to [peer] that all asked for the lane before the first had it, and what the platform says [then]. */
    private fun storm(
        platform: Platform,
        peer: PathKey = PEER,
        then: List<SaidAt> = emptyList(),
    ): Cost =
        asking(platform, peer, LinkReports.NotReported) {
            // The platform's later words are heard by all at once: the first rig says them, and drives the lane all share.
            finish(List(STORM) { ask() }.mapIndexed { n, ask -> begin(ask, if (n == 0) then else emptyList()) })
        }

    private fun asking(
        platform: Platform,
        peer: PathKey,
        links: LinkReports,
        connects: suspend Lane.() -> Unit,
    ): Cost {
        lateinit var lane: Lane
        recordedBlocking {
            lane = Lane(platform, peer, routeTo(peer), links)
            lane.connects()
        }
        return Cost(lane.questions, lane.secondSockets)
    }

    /** The setup lane, its routes and its platform, as the connects and their feeds share them. */
    private class Lane(
        private val platform: Platform,
        private val peer: PathKey,
        private val route: UdpSocketChannelFactory,
        private val links: LinkReports,
    ) {
        private val device =
            WalkedDevice(platform.start, links, WalkAddress.First).apply {
                // Said and confirmed: a word from here on says what was said before.
                if (platform.start == FirstName.Named) says(Says.A)
            }
        private val turns = TurnQueue()
        private val answers = RouteAnswers()
        private val probe: suspend (UdpSocketChannelFactory) -> RouteSource = { device.route().also { questions++ } }
        var questions = 0
            private set
        var secondSockets = 0
            private set

        fun ask() = RouteAsk(device, probe)

        /** One connect's turn of the lane, up to its feed. */
        suspend fun begin(
            ask: RouteAsk,
            later: List<SaidAt>,
        ): Pair<NetworkOrdersRig, NetworkOrdersRig.Run> {
            val before = device.heardSoFar()
            answers.routeFor(peer, route, ask)
            repeat(platform.words) { device.says(Says.A) }
            val on = openedOn(reachOf(peer), FirstPin.Default, before, device.heardSoFar(), pathKeyOf("127.0.0.1", 0))
            val rig = NetworkOrdersRig(turns) { _, question -> answers.routeFor(peer, route, RouteAsk(device, probe, question.asked)) }
            return rig to rig.begin(Opened(checkNotNull(Says.A.spot), on, before, device, later, links, reachOf(peer)))
        }

        fun finish(connected: List<Pair<NetworkOrdersRig, NetworkOrdersRig.Run>>) {
            for ((rig, run) in connected) secondSockets += rig.finish(run).sockets
        }
    }

    private suspend fun routeTo(peer: PathKey) =
        UdpSocketChannelFactory(
            UdpSocket.resolve(Host("192.0.2.1"), Port(peer.port)).getOrElse { error("$it") },
            SocketAddressCodec(hostSockAddrLayout),
            BufferFactory.Default,
            BufferFactory.Default,
            MAX_DATAGRAM,
            LocalEndpointSupport.Bindable,
        )

    private companion object {
        const val STORM = 32

        /** What the connection sends when it is told that its network is usable, as its socket gets that network's name. */
        const val WORD_PROBES = 2
        val PEER = pathKeyOf("192.0.2.1", 4433)
        val LOOPBACK = pathKeyOf("127.0.0.1", 4433)
    }
}

@file:OptIn(ExperimentalForInheritanceCoroutinesApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.address.Host
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.io.Deadline
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.io.datagram.ReceiveResult
import com.ditchoom.network.InternetAccess
import com.ditchoom.network.NetworkId
import com.ditchoom.network.NetworkKind
import com.ditchoom.network.NetworkMonitor
import com.ditchoom.network.NetworkState
import com.ditchoom.quic.ClientMigration
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.quiche.RouteProbeFailure
import com.ditchoom.quic.quiche.RouteSource
import com.ditchoom.quic.quiche.core.conn.MismatchResponse
import com.ditchoom.quic.quiche.core.testing.FakeIo
import com.ditchoom.quic.quiche.core.testing.RealClock
import com.ditchoom.quic.quiche.core.testing.RealTime
import com.ditchoom.quic.quiche.core.testing.SocketView
import com.ditchoom.quic.quiche.core.udp.BatchSent
import com.ditchoom.quic.quiche.core.udp.Beside
import com.ditchoom.quic.quiche.core.udp.EndpointLinks
import com.ditchoom.quic.quiche.core.udp.LeftWrites
import com.ditchoom.quic.quiche.core.udp.ReceiveBatch
import com.ditchoom.quic.quiche.core.udp.SendBatch
import com.ditchoom.quic.quiche.core.udp.SocketPin
import com.ditchoom.quic.quiche.core.udp.SocketTicket
import com.ditchoom.quic.quiche.link.HeldLinks
import com.ditchoom.quic.quiche.link.LinkNotHeld
import com.ditchoom.quic.quiche.loadQuicheApi
import com.ditchoom.quic.quiche.withPort
import com.ditchoom.testkit.flight.holdingALoopOnPurpose
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.testsuite.quic.skipOnMissingNativeLib
import com.ditchoom.trace.TraceEvent
import com.ditchoom.trace.TraceSink
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalForInheritanceCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withTimeout
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

private val realClock = RealClock(RealTime.LoopbackSocket)

/**
 * The network monitor's news reaches a real core connection as connection work: no usable network keeps it (the idle
 * timeout bounds an outage), and a usable network back has it send at once.
 */
class CoreNetworkFeedTests {
    private class FakeMonitor : NetworkMonitor {
        override val state = MutableStateFlow<NetworkState>(UP)

        override fun close() = Unit
    }

    /**
     * A monitor whose state the feed subscribes to only once [subscribe] completes, as when the setup lane the feed
     * starts on is busy: what changed before then is in the state's value when the subscription begins.
     */
    private class LateSubscription : NetworkMonitor {
        val held = MutableStateFlow(WIFI_BEFORE)
        val subscribe = CompletableDeferred<Unit>()
        override val state: StateFlow<NetworkState> =
            object : StateFlow<NetworkState> by held {
                override suspend fun collect(collector: FlowCollector<NetworkState>): Nothing {
                    subscribe.await()
                    held.collect(collector)
                }
            }

        override fun close() = Unit
    }

    /**
     * A socket of a network that went away, as Android leaves it: sends are taken and go nowhere, and nothing arrives,
     * until a socket is opened beside it on the new network.
     */
    private class DeadAfterOutage(
        val real: EndpointLinks,
    ) : EndpointLinks by real {
        @Volatile var dead = false

        @Volatile var opened = 0

        /** When set, the loop's promotion of the second socket waits for it (bounded), as a loop that came to it late does. */
        @Volatile var promoteGate: CountDownLatch? = null

        @Volatile var promoteArrived = false

        override fun carry(
            ticket: SocketTicket,
            left: LeftWrites,
        ) {
            promoteArrived = true
            holdingALoopOnPurpose("the loop's promote is held to show the old socket carries until it runs") {
                promoteGate?.await(10, TimeUnit.SECONDS)
            }
            real.carry(ticket, left)
        }

        override fun open(
            ticket: SocketTicket,
            bind: PeerKey,
            pin: SocketPin,
        ): Beside =
            real.open(ticket, bind, pin).also {
                dead = false
                opened++
            }

        override fun send(batch: SendBatch): BatchSent = if (dead) BatchSent.All else real.send(batch)

        override fun receive(
            ticket: SocketTicket,
            into: ReceiveBatch,
        ): ReceiveResult {
            val got = real.receive(ticket, into)
            if (!dead || got !is ReceiveResult.Got) return got
            into.release()
            return ReceiveResult.Empty
        }
    }

    /**
     * A socket whose second socket hears nothing, as a new address the peer's answers never reach. [secondClosed]
     * completes once the loop closed a second socket, which can come after the flight marks the move given up.
     */
    private class SecondGoesNowhere(
        val real: EndpointLinks,
    ) : EndpointLinks by real {
        @Volatile var opened = 0

        @Volatile var closedSeconds = 0

        /** The ticket of the socket last opened beside the carrying one; the first socket's is never one. */
        @Volatile var second = SocketTicket.FIRST
            private set

        /** Completed when the move opens its socket beside the carrying one. */
        val secondOpened = CompletableDeferred<Unit>()

        val secondClosed = CompletableDeferred<Unit>()

        override fun open(
            ticket: SocketTicket,
            bind: PeerKey,
            pin: SocketPin,
        ): Beside =
            real.open(ticket, bind, pin).also {
                opened++
                second = ticket
                secondOpened.complete(Unit)
            }

        override fun close(ticket: SocketTicket) {
            closedSeconds++
            real.close(ticket)
            secondClosed.complete(Unit)
        }

        override fun receive(
            ticket: SocketTicket,
            into: ReceiveBatch,
        ): ReceiveResult {
            val got = real.receive(ticket, into)
            if (ticket != second || second == SocketTicket.FIRST) return got
            into.release()
            return ReceiveResult.Empty
        }
    }

    /** A client io's second socket, seen from outside: whether it holds one. */
    private sealed interface SecondHandle {
        fun open(): Boolean

        class Link(
            private val io: HeldLinks,
            private val ticket: SocketTicket,
        ) : SecondHandle {
            /** The io has nothing to watch for a ticket whose socket is not open. */
            override fun open(): Boolean =
                try {
                    io.waitsOf(ticket) !== io.carryingWaits()
                } catch (_: LinkNotHeld) {
                    false
                }
        }

        companion object {
            fun of(
                io: EndpointLinks,
                ticket: SocketTicket,
            ): SecondHandle =
                when (io) {
                    is HeldLinks -> Link(io, ticket)
                    else -> throw AssertionError("no view of ${io::class}")
                }
        }
    }

    /** [client]'s flight recording, in order. */
    private suspend fun flightOf(client: CoreClient): List<TraceEvent> {
        val recorded = ArrayList<TraceEvent>()
        client.connection.dumpFlight(TraceSink { recorded += it })
        return recorded
    }

    /** The path marks of [client]'s flight recording, in order. */
    private suspend fun marksOf(client: CoreClient): List<String> =
        flightOf(client).filterIsInstance<TraceEvent.PathState>().map { it.phase }

    /** Returns once [client]'s flight recording shows [mark]. */
    private suspend fun awaitMark(
        client: CoreClient,
        mark: String,
    ) = withTimeout(5.seconds) { while (mark !in marksOf(client)) delay(5) }

    private suspend fun connectWatched(
        port: Int,
        monitor: NetworkMonitor,
        wrapIo: (EndpointLinks) -> EndpointLinks = { it },
        routeSource: suspend (com.ditchoom.quic.quiche.UdpSocketChannelFactory) -> RouteSource = { it.routeSourceAddress() },
        migration: ClientMigration = ClientMigration.WhenPossible,
    ): CoreClient =
        onIo {
            coreConnect(
                mismatch = MismatchResponse.Fail,
                host = Host("127.0.0.1"),
                port = port,
                identity = Host("localhost"),
                options = coreTestOptions.withMigration(migration),
                factory = BufferFactory.Default,
                api = loadQuicheApi(),
                deadline = ConnectDeadline.after(10.seconds, realClock.clocks),
                readPolicy = Deadline.Within(10.seconds),
                writePolicy = Deadline.Within(10.seconds),
                wrapIo = wrapIo,
                routeSource = routeSource,
                loops = realClock.loops,
                // The loopback server stands for one over the monitor's networks.
                reach = { PeerReach.OverANetwork },
                network = { monitor },
            )
        }

    @Test
    fun theSameAddressOnANewNetworkOpensASocketOnAFreshPortAndTheConnectionEchoesFromIt() =
        recordedBlocking {
            skipOnMissingNativeLib(CoreNetworkFeedTests::class) {
                withEchoServer(realClock) { port ->
                    val monitor = FakeMonitor()
                    monitor.state.value = WIFI_BEFORE
                    var io = DeadAfterOutage(FakeIo())
                    val client = connectWatched(port, monitor, wrapIo = { DeadAfterOutage(it).also { wrapped -> io = wrapped } })
                    val socket = SocketView.of(io.real)
                    val before = socket.identity()
                    val bound = socket.local()
                    val warm = Random(1).nextBytes(500)
                    assertContentEquals(warm, echoOver(client.connection.openStream(), warm))

                    monitor.state.value = NetworkState.Offline
                    io.dead = true
                    val payload = Random(7).nextBytes(2_000)
                    val stream = client.connection.openStream()
                    val echo = async { echoOver(stream, payload) }
                    // The probe timer backs off with every one that fires unanswered: wait for the backoffs, not for a time.
                    val outage = flightOf(client).count { it is TraceEvent.TimerFired }
                    withTimeout(60.seconds) {
                        while (flightOf(client).count { it is TraceEvent.TimerFired } - outage < BACKOFFS) delay(10.milliseconds)
                    }
                    monitor.state.value = WIFI_AFTER
                    assertContentEquals(payload, echo.await())

                    // The old socket carried until the new one did: the new one is a socket of its own, on the same address.
                    assertEquals(1, io.opened, "one socket was opened beside the old one")
                    // The loop promotes the new socket after the echo may already have crossed it: wait for the promotion, and only
                    // then read which socket carries (until then it is the old one, which the next test holds in place).
                    withTimeout(10.seconds) { while (socket.local() == bound) delay(5) }
                    socket.assertReplaced(before)
                    val now = socket.local() as PeerKey
                    val was = bound as PeerKey
                    assertTrue(now.port != was.port, "the new socket shares no port with the old one: $now, $was")
                    assertEquals(was.withPort(now.port), now, "on the same address")
                    val marks = marksOf(client)
                    assertTrue("Rehomed" in marks && "Moved" in marks && "Migrated" in marks, "the flight recording shows it: $marks")
                    client.connection.close(QuicError.NoError)
                }
            }
        }

    /**
     * Between the move and the loop's promotion of the new socket the carrying socket is the old one, and its address is
     * the old port: the new socket is open beside it, on a port of its own, and carries from the promotion. A caller that
     * reads the address in that window sees the old port, as one that reads it as soon as the echo returns can. Forced here
     * by a promotion that waits for the test.
     */
    @Test
    fun theCarryingSocketIsTheOldOneUntilTheLoopPromotesTheNewOne() =
        recordedBlocking {
            skipOnMissingNativeLib(CoreNetworkFeedTests::class) {
                withEchoServer(realClock) { port ->
                    val monitor = FakeMonitor()
                    monitor.state.value = WIFI_BEFORE
                    var io = DeadAfterOutage(FakeIo())
                    val client = connectWatched(port, monitor, wrapIo = { DeadAfterOutage(it).also { wrapped -> io = wrapped } })
                    val socket = SocketView.of(io.real)
                    val bound = socket.local()
                    val warm = Random(1).nextBytes(500)
                    assertContentEquals(warm, echoOver(client.connection.openStream(), warm))

                    val gate = CountDownLatch(1)
                    io.promoteGate = gate
                    monitor.state.value = NetworkState.Offline
                    io.dead = true
                    val payload = Random(7).nextBytes(2_000)
                    val stream = client.connection.openStream()
                    val echo = async { echoOver(stream, payload) }
                    val outage = flightOf(client).count { it is TraceEvent.TimerFired }
                    withTimeout(60.seconds) {
                        while (flightOf(client).count { it is TraceEvent.TimerFired } - outage < BACKOFFS) delay(10.milliseconds)
                    }
                    monitor.state.value = WIFI_AFTER
                    withTimeout(30.seconds) { while (!io.promoteArrived) delay(5) }
                    assertEquals(1, io.opened, "the new socket is open beside the old one")
                    assertEquals(bound, socket.local(), "the old socket still carries, so its address is the old port")
                    gate.countDown()
                    assertContentEquals(payload, withTimeout(30.seconds) { echo.await() })
                    withTimeout(10.seconds) { while (socket.local() == bound) delay(5) }
                    assertTrue((socket.local() as PeerKey).port != (bound as PeerKey).port, "the promoted socket has a port of its own")
                    client.connection.close(QuicError.NoError)
                }
            }
        }

    /**
     * On real sockets: the route to the peer leaves from another address, so the client's socket moves there, on a port
     * of its own, the path from it is validated, and the connection migrates and echoes over it. The wildcard stands
     * in for a second interface address, which loopback alone does not have on every platform. The route to it is
     * answered [ROUTE_ANSWER] late, as a real route probe is: the move happens off the test's thread, after it.
     */
    @Test
    fun aRouteFromAnotherAddressMovesTheSocketAndTheConnectionEchoesFromIt() =
        recordedBlocking {
            skipOnMissingNativeLib(CoreNetworkFeedTests::class) {
                withEchoServer(realClock) { port ->
                    val monitor = FakeMonitor()
                    monitor.state.value = WIFI_BEFORE
                    var source: RouteSource = RouteSource.Resolved("127.0.0.1")
                    var io = DeadAfterOutage(FakeIo())
                    val client =
                        connectWatched(
                            port,
                            monitor,
                            wrapIo = { DeadAfterOutage(it).also { wrapped -> io = wrapped } },
                            routeSource = {
                                if (source == WILDCARD) delay(ROUTE_ANSWER)
                                source
                            },
                        )
                    val socket = SocketView.of(io.real)
                    val bound = socket.local()
                    val warm = Random(1).nextBytes(500)
                    assertContentEquals(warm, echoOver(client.connection.openStream(), warm))

                    source = WILDCARD
                    monitor.state.value = WIFI_AFTER
                    // The echo crosses the move only once the socket moved: one sent before it is answered on the old path.
                    awaitMark(client, "Moved")
                    val payload = Random(7).nextBytes(2_000)
                    val echoed = withTimeout(5.seconds) { echoOver(client.connection.openStream(), payload) }

                    assertContentEquals(payload, echoed)
                    // The loop promotes the new socket after the echo may already have crossed it: wait for the promotion.
                    withTimeout(10.seconds) { while (socket.local() == bound) delay(5) }
                    assertTrue(socket.local() != bound, "the socket moved to a new local endpoint: ${socket.local()}")
                    val marks = marksOf(client)
                    assertTrue("Moved" in marks && "Migrated" in marks, "the flight recording shows the move: $marks")
                    client.connection.close(QuicError.NoError)
                }
            }
        }

    /**
     * On real sockets: the route moves to another address whose path never answers, the connection echoes on through the
     * probes from the socket it had, the move is given up, and its socket is closed: the io holds no second socket.
     */
    @Test
    fun aMoveWhosePathNeverAnswersClosesItsSocketAndKeepsEchoingOnTheOldOne() =
        recordedBlocking {
            skipOnMissingNativeLib(CoreNetworkFeedTests::class) {
                withEchoServer(realClock) { port ->
                    val monitor = FakeMonitor()
                    monitor.state.value = WIFI_BEFORE
                    var source: RouteSource = RouteSource.Resolved("127.0.0.1")
                    var io = SecondGoesNowhere(FakeIo())
                    val client =
                        connectWatched(
                            port,
                            monitor,
                            wrapIo = { SecondGoesNowhere(it).also { wrapped -> io = wrapped } },
                            routeSource = { source },
                        )
                    val socket = SocketView.of(io.real)
                    val bound = socket.local()
                    val warm = Random(1).nextBytes(500)
                    assertContentEquals(warm, echoOver(client.connection.openStream(), warm))

                    source = WILDCARD
                    monitor.state.value = WIFI_AFTER
                    // The move opens its socket from the loop; the test's own hang guard bounds the wait for that event.
                    withTimeout(5.seconds) { io.secondOpened.await() }
                    val second = SecondHandle.of(io.real, io.second)
                    assertTrue(second.open(), "the move opened a socket beside the carrying one")
                    val payload = Random(7).nextBytes(2_000)
                    withTimeout(MOVE_GIVEN_UP) {
                        while ("Abandoned" !in marksOf(client)) {
                            assertContentEquals(payload, echoOver(client.connection.openStream(), payload))
                            delay(200)
                        }
                    }
                    // The mark is the connection's; the close is the loop's, in its next pass (AbandonedMoveCloseOrderTests).
                    withTimeout(5.seconds) { io.secondClosed.await() }
                    assertEquals(1, io.closedSeconds, "the move's socket was closed")
                    assertTrue(!second.open(), "the move's socket did not outlive it")
                    assertEquals(bound, socket.local(), "the carrying socket carried on")
                    assertContentEquals(payload, echoOver(client.connection.openStream(), payload))
                    assertIs<EdgeEnd.Open>(client.connection.end())
                    client.connection.close(QuicError.NoError)
                }
            }
        }

    /**
     * On real sockets: the route moves to an address this host does not hold, so the socket beside the carrying one cannot
     * be bound there. The move is refused and recorded, and the connection stays open on the socket it had, echoing.
     */
    @Test
    fun aRouteToAnAddressThatCannotBeBoundStaysOnTheOldSocket() =
        recordedBlocking {
            skipOnMissingNativeLib(CoreNetworkFeedTests::class) {
                withEchoServer(realClock) { port ->
                    val monitor = FakeMonitor()
                    monitor.state.value = WIFI_BEFORE
                    var source: RouteSource = RouteSource.Resolved("127.0.0.1")
                    var io = SecondGoesNowhere(FakeIo())
                    val client =
                        connectWatched(
                            port,
                            monitor,
                            wrapIo = { SecondGoesNowhere(it).also { wrapped -> io = wrapped } },
                            routeSource = { source },
                        )
                    val socket = SocketView.of(io.real)
                    val bound = socket.local()
                    val warm = Random(1).nextBytes(500)
                    assertContentEquals(warm, echoOver(client.connection.openStream(), warm))

                    source = UNHELD
                    monitor.state.value = WIFI_AFTER
                    awaitMark(client, "OpenRefused")
                    assertEquals(1, io.opened, "the move tried to open its socket")
                    assertIs<EdgeEnd.Open>(client.connection.end(), "a refused move does not end the connection")
                    val payload = Random(7).nextBytes(2_000)
                    assertContentEquals(payload, withTimeout(5.seconds) { echoOver(client.connection.openStream(), payload) })
                    assertEquals(bound, socket.local(), "the carrying socket carried on")
                    client.connection.close(QuicError.NoError)
                }
            }
        }

    @Test
    fun aClientThatDoesNotMoveOnItsOwnKeepsItsSocketAndItsConnectionWhenANewAddressTakesTheRoute() =
        recordedBlocking {
            skipOnMissingNativeLib(CoreNetworkFeedTests::class) {
                withEchoServer(realClock) { port ->
                    val monitor = FakeMonitor()
                    monitor.state.value = WIFI_BEFORE
                    var source: RouteSource = RouteSource.Resolved("127.0.0.1")
                    val client = connectWatched(port, monitor, routeSource = { source }, migration = ClientMigration.Never)

                    monitor.state.value = NetworkState.Offline
                    delay(200)
                    // The v6 lane of the walk: the new network comes up unvalidated with only a link-local address...
                    source = RouteSource.Unresolved(RouteProbeFailure.SourceAddressUnknown)
                    monitor.state.value = NetworkState.Routable(AFTER, InternetAccess.Observed.Pending)
                    delay(300)
                    assertIs<EdgeEnd.Open>(client.connection.end(), "no route yet is ridden out")
                    // ...and is validated with a new privacy address: the bound one is not on it.
                    source = RouteSource.Resolved("192.0.2.7")
                    monitor.state.value = NetworkState.Routable(AFTER, InternetAccess.Observed.Confirmed)

                    // The report is a hint: the bound address still carries here, so the connection lives and delivers.
                    delay(300)
                    assertIs<EdgeEnd.Open>(client.connection.end(), "a route from another address ended the connection")
                    val payload = Random(11).nextBytes(2_000)
                    assertContentEquals(payload, withTimeout(5.seconds) { echoOver(client.connection.openStream(), payload) })
                    client.connection.close(QuicError.NoError)
                }
            }
        }

    /**
     * A move the monitor reported after the connect returned but before the feed subscribed to it is followed: the feed
     * compares what it reads first with the network the connect opened on, rather than taking that first reading as it.
     */
    @Test
    fun aMoveReportedBeforeTheFeedSubscribesIsFollowed() =
        recordedBlocking {
            skipOnMissingNativeLib(CoreNetworkFeedTests::class) {
                withEchoServer(realClock) { port ->
                    val monitor = LateSubscription()
                    var source: RouteSource = RouteSource.Resolved("127.0.0.1")
                    val client = connectWatched(port, monitor, routeSource = { source })
                    val warm = Random(1).nextBytes(500)
                    assertContentEquals(warm, echoOver(client.connection.openStream(), warm))

                    source = WILDCARD
                    monitor.held.value = WIFI_AFTER
                    monitor.subscribe.complete(Unit)
                    awaitMark(client, "Migrated")
                    val payload = Random(7).nextBytes(2_000)
                    assertContentEquals(payload, withTimeout(5.seconds) { echoOver(client.connection.openStream(), payload) })
                    client.connection.close(QuicError.NoError)
                }
            }
        }

    /**
     * The network, and with it the address the route leaves from, changed while the connect was opening its socket: the socket is on the
     * one before, so the connection moves once its handshake is confirmed.
     */
    @Test
    fun aNetworkThatChangesWhileTheSocketIsBeingOpenedIsMovedTo() =
        recordedBlocking {
            skipOnMissingNativeLib(CoreNetworkFeedTests::class) {
                withEchoServer(realClock) { port ->
                    val monitor = FakeMonitor()
                    monitor.state.value = WIFI_BEFORE
                    var source: RouteSource = RouteSource.Resolved("127.0.0.1")
                    val client =
                        connectWatched(port, monitor, routeSource = {
                            source.also {
                                source = WILDCARD
                                monitor.state.value = WIFI_AFTER
                            }
                        })
                    awaitMark(client, "Migrated")
                    val payload = Random(7).nextBytes(2_000)
                    assertContentEquals(payload, withTimeout(5.seconds) { echoOver(client.connection.openStream(), payload) })
                    client.connection.close(QuicError.NoError)
                }
            }
        }

    @Test
    fun anOutageOfSeveralSecondsKeepsTheConnectionAndItEchoesOnceTheNetworkReturns() =
        recordedBlocking {
            skipOnMissingNativeLib(CoreNetworkFeedTests::class) {
                withEchoServer(realClock) { port ->
                    val monitor = FakeMonitor()
                    val client = connectWatched(port, monitor)
                    monitor.state.value = NetworkState.Offline
                    delay(4_000)
                    assertIs<EdgeEnd.Open>(client.connection.end(), "no usable network does not end the connection")
                    monitor.state.value = UP
                    val payload = Random(7).nextBytes(2_000)
                    assertContentEquals(payload, echoOver(client.connection.openStream(), payload))
                    client.connection.close(QuicError.NoError)
                }
            }
        }

    private companion object {
        val WILDCARD = RouteSource.Resolved("0.0.0.0")

        /** An address of TEST-NET-1 (RFC 5737), which no host of the suite holds: a socket cannot be bound to it. */
        val UNHELD = RouteSource.Resolved("192.0.2.1")
        val ROUTE_ANSWER = 100.milliseconds

        /** Unanswered timer fires after which quiche's next one is more than a second off (each doubles the one before). */
        const val BACKOFFS = 6

        /** Past three failed validations of a move and the waits between them, on real time. */
        val MOVE_GIVEN_UP = 30.seconds

        val UP: NetworkState = NetworkState.Routable(NetworkId.Unidentified, InternetAccess.Unobserved)
        val BEFORE = NetworkId.Link(NetworkKind.Wifi, 518_801_772_557L)
        val AFTER = NetworkId.Link(NetworkKind.Wifi, 523_096_739_853L)
        val WIFI_BEFORE: NetworkState = NetworkState.Routable(BEFORE, InternetAccess.Observed.Confirmed)
        val WIFI_AFTER: NetworkState = NetworkState.Routable(AFTER, InternetAccess.Observed.Pending)
    }
}

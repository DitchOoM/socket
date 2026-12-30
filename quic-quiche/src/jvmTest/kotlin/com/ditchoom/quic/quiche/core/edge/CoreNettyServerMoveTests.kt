package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.writeBytes
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.io.datagram.ReceiveResult
import com.ditchoom.io.writeFully
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.quiche.NettyQuicEchoServer
import com.ditchoom.quic.quiche.PathDelayRelay
import com.ditchoom.quic.quiche.ScopedReadResult
import com.ditchoom.quic.quiche.core.testing.RealClock
import com.ditchoom.quic.quiche.core.testing.RealTime
import com.ditchoom.quic.quiche.core.udp.Beside
import com.ditchoom.quic.quiche.core.udp.EndpointLinks
import com.ditchoom.quic.quiche.core.udp.LeftWrites
import com.ditchoom.quic.quiche.core.udp.ReceiveBatch
import com.ditchoom.quic.quiche.core.udp.SocketPin
import com.ditchoom.quic.quiche.core.udp.SocketTicket
import com.ditchoom.quic.quiche.loadQuicheApi
import com.ditchoom.quic.quiche.read
import com.ditchoom.quic.read
import com.ditchoom.quic.trust.QuicCertificateCheck
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.testsuite.quic.skipOnMissingNativeLib
import com.ditchoom.transport.tls.ApplicationProtocol
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

private val realClock = RealClock(RealTime.ForeignPeer)

/**
 * A core client moving by its route against a QUIC server this library did not write (Netty's QUIC codec, stock quiche
 * underneath): every other move test has this library on both ends, so a mistake the client and the server share would
 * pass them all. Netty's quiche links one of the client's ids to each path it answered on and frees none on its own.
 */
class CoreNettyServerMoveTests {
    /**
     * A stream opened before the move carries on byte-exact after it, and Netty follows the client to its new address.
     * The move is made with nothing of the stream in flight.
     */
    @Test
    fun aStreamOpenedBeforeAMoveStaysByteExactAfterItAgainstANettyServer() =
        netty(NETTY_DEFAULT_ID_LIMIT) { server ->
            val mover = RouteMover()
            val client = connected(mover, server.port)
            val stream = client.connection.openStream()
            assertContentEquals(WARM, echoOver(stream, WARM))
            val before = server.peers()

            mover.move()
            client.awaitMigrations(1)
            val payload = Random(1).nextBytes(AFTER_MOVE_BYTES)
            assertContentEquals(payload, echoOver(stream, payload), "every byte written after the move came back, in order")

            nettyFollowed(server, before)
            client.connection.close(QuicError.NoError)
        }

    /**
     * The no-delay control: a stream being echoed on loopback when the client moves comes back byte-exact and Netty
     * follows the client. Little of it is in flight toward the left socket on loopback, so the drain may go unused.
     */
    @Test
    fun aStreamBeingEchoedOnLoopbackStaysByteExactAcrossAMoveAgainstANettyServer() = movesMidStream(Duration.ZERO, Drain.MayGoUnused)

    /**
     * With 15 ms each way and the move made once [MOVE_AFTER] bytes of a [MID_STREAM_BYTES] echo came back, Netty has
     * packets in flight toward the socket the client leaves, and stock quiche never resends them: the client reads that
     * socket for a drain, and quiche takes what arrives there on the path it left. The stream comes back byte-exact.
     */
    @Test
    fun aStreamStaysByteExactAcrossAMoveAgainstANettyServerOnAPathWithARoundTripTime() = movesMidStream(15.milliseconds, Drain.Used)

    /** Whether a mid-stream move must have read anything on the left socket's path. */
    private enum class Drain { Used, MayGoUnused }

    /** What the relay does with the datagrams between the client and the server after the landing. */
    private enum class LeftPath { Open, SwitchHeldBack }

    /**
     * The order that stalled a download for good, forced by signals: from the landing the relay keeps what the client sends
     * from its new address (so the server cannot switch to it) and what the server sends toward the left socket. Only
     * once the move has outlived what the client used to wait (three PTOs, 150 ms at least, so [PAST_THE_OLD_BOUND]) and
     * data-sized datagrams are kept for the left socket, they are delivered there, and only after they were read is the
     * server let hear the new address. Netty's quiche never resends what it sent toward the old address, so the echo
     * finishes byte-exact only if the left socket was still open and read.
     *
     * A stock quiche server does not resend what it sent to an address that disappeared: when the old network is really
     * gone, and the server switches only afterwards, the download can stop; no client can recover bytes the server never
     * sends again.
     */
    @Test
    fun aStreamStaysByteExactWhenTheServerSwitchesLongAfterTheLandingAndWhatItSentTheLeftSocketArrivesFirst() =
        movesMidStream(15.milliseconds, Drain.MayGoUnused, LeftPath.SwitchHeldBack)

    /** The client's io, counting the datagrams read on its second socket once a promotion left the old one there. */
    private class LeftReads(
        private val inner: EndpointLinks,
        private val onPromoted: () -> Unit = {},
        private val onLeftClosed: () -> Unit = {},
    ) : EndpointLinks by inner {
        /** Whether the client's loop closed the left socket. */
        val leftClosed = AtomicBoolean(false)

        private val promoted = AtomicBoolean(false)

        @Volatile
        private var carrying = SocketTicket.FIRST

        /** The [System.nanoTime] of the last promotion; 0 before one. */
        @Volatile
        var promotedAtNanos = 0L
        val reads = AtomicInteger(0)

        override fun carry(
            ticket: SocketTicket,
            left: LeftWrites,
        ) {
            inner.carry(ticket, left)
            carrying = ticket
            promotedAtNanos = System.nanoTime()
            promoted.set(true)
            onPromoted()
        }

        /** The left socket is closed first, then [onLeftClosed] runs: a signal of the order, not a wait. */
        override fun close(ticket: SocketTicket) {
            val wasLeft = promoted.getAndSet(false)
            inner.close(ticket)
            if (wasLeft) {
                leftClosed.set(true)
                onLeftClosed()
            }
        }

        override fun receive(
            ticket: SocketTicket,
            into: ReceiveBatch,
        ): ReceiveResult {
            val got = inner.receive(ticket, into)
            when (got) {
                is ReceiveResult.Got, is ReceiveResult.Backlog -> if (promoted.get() && ticket != carrying) reads.addAndGet(into.count)
                is ReceiveResult.Empty, is ReceiveResult.Refused, is ReceiveResult.PeerRefused -> Unit
            }
            return got
        }

        override fun open(
            ticket: SocketTicket,
            bind: PeerKey,
            pin: SocketPin,
        ): Beside {
            promoted.set(false)
            return inner.open(ticket, bind, pin)
        }
    }

    /**
     * More moves than the client's own `active_connection_id_limit`, against a server that allows eight ids: quiche hands the
     * server no more than the lesser limit, so once the server holds none of the client's ids spare the client pushes one
     * more out (RFC 9000 §5.1.1), and every move lands.
     */
    @Test
    fun theClientKeepsMovingPastItsConnectionIdLimitAgainstANettyServer() =
        netty(ROOMY_ID_LIMIT) { server ->
            val client = movesLand(server, RouteMover(), MOVES_PAST_THE_LIMIT)
            assertTrue("PushedOut" in client.pathMarks(), "no id was pushed out: ${client.pathMarks()}")
            client.connection.close(QuicError.NoError)
        }

    /**
     * Fingerprint of stock quiche (Netty's codec): a path it answered on keeps one of the client's ids for good, because a
     * Retire Prior To that retires that id relinks the path to the replacement (lib.rs NEW_CONNECTION_ID handling) rather
     * than freeing it. At the server's limit of four, three moves land and the third pushes the original path's id out;
     * the fourth finds no id to open a path on, and the connection stays where it is, echoing. The spec limit is kept: the
     * client never holds the server to more ids than it allowed.
     */
    @Test
    fun aStockQuicheServerAdmitsAsManyPathsAsItsLimitAndTheConnectionOutlivesTheNextMove() =
        netty(STOCK_LIMIT) { server ->
            val mover = RouteMover()
            val client = movesLand(server, mover, STOCK_LIMIT.toInt() - 1)
            assertTrue("PushedOut" in client.pathMarks(), "the left path's id was never pushed out: ${client.pathMarks()}")
            mover.move()
            // The refused move resolves when quiche gives up validating its path (ProbeFailed, about 3 s after the move). The test used
            // to wait the whole MOVE_WAIT for Abandoned, which comes only after more backoff and never came in it: its answer was ignored.
            assertTrue(
                withTimeoutOrNull(MOVE_WAIT) { while ("ProbeFailed" !in client.pathMarks()) delay(POLL) } != null,
                "the refused move's probe never failed: ${client.pathMarks()}",
            )
            assertEquals(STOCK_LIMIT.toInt() - 1, client.pathMarks().count { it == "Migrated" }, "${client.pathMarks()}")
            val payload = Random(STOCK_LIMIT.toInt()).nextBytes(ECHO_BYTES)
            assertContentEquals(payload, echoOver(client.connection.openStream(), payload), "the echo after the refused move")
            assertEquals(EdgeEnd.Open, client.connection.end(), "the connection lives: ${client.pathMarks()}")
            client.connection.close(QuicError.NoError)
        }

    /**
     * Against a server with room for two paths (Netty's default `active_connection_id_limit`), the first move lands and
     * pushes the original path's id out; a second the server cannot admit (the stock relink above) leaves the connection on
     * the path it has, echoing.
     */
    @Test
    fun aSecondMoveAgainstAServerWithRoomForTwoPathsLeavesTheConnectionEchoing() =
        netty(NETTY_DEFAULT_ID_LIMIT) { server ->
            val mover = RouteMover()
            val client = connected(mover, server.port)
            assertContentEquals(WARM, echoOver(client.connection.openStream(), WARM))
            mover.move()
            client.awaitMigrations(1)
            assertContentEquals(WARM, echoOver(client.connection.openStream(), WARM), "the echo after the first move")
            assertTrue("PushedOut" in client.pathMarks(), "the original path's id was never pushed out: ${client.pathMarks()}")

            mover.move()
            val payload = Random(2).nextBytes(ECHO_BYTES)
            assertContentEquals(payload, echoOver(client.connection.openStream(), payload), "the echo after the second move")
            assertEquals(EdgeEnd.Open, client.connection.end(), "the connection lives: ${client.pathMarks()}")
            client.connection.close(QuicError.NoError)
        }

    /** A client moved by [mover] [moves] times, each landing and followed by Netty, echoing after each. */
    private suspend fun movesLand(
        server: NettyQuicEchoServer,
        mover: RouteMover,
        moves: Int,
    ): CoreClient {
        val client = connected(mover, server.port)
        assertContentEquals(WARM, echoOver(client.connection.openStream(), WARM))
        for (move in 1..moves) {
            val before = server.peers()
            mover.move()
            client.awaitMigrations(move)
            val payload = Random(move).nextBytes(ECHO_BYTES)
            assertContentEquals(payload, echoOver(client.connection.openStream(), payload), "the echo after move $move")
            nettyMovedOff(server, before)
        }
        return client
    }

    private fun movesMidStream(
        oneWay: Duration,
        drain: Drain,
        leftPath: LeftPath = LeftPath.Open,
    ) = netty(NETTY_DEFAULT_ID_LIMIT) { server ->
        val relay = if (oneWay > Duration.ZERO) PathDelayRelay(InetSocketAddress("127.0.0.1", server.port), oneWay) else null
        try {
            val received = ReceivedBytes(MID_STREAM_BYTES)
            val mover = RouteMover()
            val port = relay?.port ?: server.port
            var left: LeftReads? = null
            val released = AtomicReference<List<Int>?>(null)
            val keep = leftPath == LeftPath.SwitchHeldBack
            val client =
                connected(mover, port) { io ->
                    LeftReads(
                        io,
                        onPromoted = {
                            if (keep) {
                                relay?.let {
                                    it.holdTowardClient(it.clientPorts().first())
                                    it.holdTowardServer(it.clientPorts().last())
                                }
                            }
                        },
                    ).also { left = it }
                }
            val evidence = checkNotNull(moves)
            evidence.relay = relay
            evidence.received = { received.size }
            assertContentEquals(WARM, echoOver(client.connection.openStream(), WARM))
            val before = server.peers()

            val payload = Random(1).nextBytes(MID_STREAM_BYTES)
            val stream = client.connection.openStream()
            val reader =
                async {
                    while (received.size < payload.size) {
                        if (stream.read(MOVE_WAIT) { received.add(it) } !is ScopedReadResult.Data<*>) break
                    }
                }
            val writer =
                async {
                    stream.writeFully(
                        BufferFactory.Default.allocate(payload.size.bytes).apply {
                            writeBytes(payload)
                            resetForRead()
                        },
                        MOVE_WAIT,
                    )
                }
            withTimeout(MOVE_WAIT) { while (received.size < MOVE_AFTER) delay(1.milliseconds) }
            evidence.mark("the route was moved")
            mover.move()
            client.awaitMigrations(1)
            evidence.mark("the client's first migration was complete")
            if (keep) {
                val held = checkNotNull(relay)
                val io = assertNotNull(left)
                val leftPort = held.clientPorts().first()
                val newPort = held.clientPorts().last()
                eventually(
                    { "the order was not forced: kept ${held.keptTowardClient(leftPort, DATA_SIZED)} data-sized datagrams for $leftPort" },
                ) {
                    held.keptTowardClient(leftPort, DATA_SIZED) > 0 &&
                        System.nanoTime() - io.promotedAtNanos >= PAST_THE_OLD_BOUND.inWholeNanoseconds
                }
                assertTrue(!io.leftClosed.get(), "the client closed the left socket while the server had not switched")
                released.set(held.releaseTowardClient(leftPort))
                evidence.mark(
                    "the left socket still open; ${checkNotNull(
                        released.get(),
                    ).size} datagrams delivered to it, the server not yet let hear",
                )
                eventually({ "nothing delivered to the left socket was read there" }) { io.reads.get() > 0 }
                held.releaseTowardServer(newPort)
            }
            withTimeout(MOVE_WAIT) {
                writer.await()
                reader.await()
            }
            assertContentEquals(payload, received.toByteArray(), "every byte written came back, in order")
            when (drain) {
                Drain.Used -> {
                    val io = assertNotNull(left)
                    val leftPort = assertNotNull(relay).clientPorts().first()
                    val inFlight = relay.sentTo(leftPort, io.promotedAtNanos)
                    // The relay's sends to the left port after the landing are what the drain can read: it is the
                    // server's own pace that decides whether any were in flight, so only those are held to a read.
                    assertTrue(
                        inFlight == 0 || io.reads.get() > 0,
                        "the relay sent $inFlight datagrams to the left port $leftPort after the landing and none was read on the left socket",
                    )
                }
                Drain.MayGoUnused -> Unit
            }

            nettyFollowed(server, before)
            assertContentEquals(WARM, echoOver(client.connection.openStream(), WARM), "a stream on the new path")
            client.connection.close(QuicError.NoError)
        } finally {
            relay?.close()
        }
    }

    private fun netty(
        idLimit: Long,
        body: suspend kotlinx.coroutines.CoroutineScope.(NettyQuicEchoServer) -> Unit,
    ) = recordedBlocking {
        skipOnMissingNativeLib(CoreNettyServerMoveTests::class) {
            NettyQuicEchoServer(certificate("cert.crt"), certificate("cert.key"), ALPN.name, idLimit).use { server ->
                val evidence = MoveEvidence(System.nanoTime(), server)
                evidence.watch(this)
                moves = evidence
                try {
                    body(server)
                } catch (failed: Throwable) {
                    withContext(NonCancellable) { evidence.freeze() }
                    throw failed
                } finally {
                    evidence.stop()
                }
            }
        }
    }

    /** What the running test leaves behind when it fails; set by [netty]. */
    private var moves: MoveEvidence? = null

    /** A client moved by [mover], noted in the failure's evidence. */
    private suspend fun connected(
        mover: RouteMover,
        port: Int,
        wrapIo: (EndpointLinks) -> EndpointLinks = { it },
    ): CoreClient =
        connectMoving(realClock, mover, port, CLIENT_OPTIONS, api = loadQuicheApi(), factory = BufferFactory.Default, wrapIo = wrapIo)
            .also { moves?.client = it }

    /** What Netty says of its paths and its socket now, for the message of a wait that ran out; asked once, when the wait is over. */
    private suspend fun nettyNow(): String = moves?.netty() ?: "no evidence was kept"

    /**
     * Netty reported the migration (its new path validated: the client answered the challenge) and its connection's sends
     * now go to a peer other than [before]. The report is awaited, not polled; its absence is told by the wait's bound.
     */
    private suspend fun nettyFollowed(
        server: NettyQuicEchoServer,
        before: List<NettyQuicEchoServer.NettyPeer>,
    ) {
        if (withTimeoutOrNull(MOVE_WAIT) { server.awaitMigration() } == null) {
            fail("Netty never reported the move: ${server.pathEvents()}\n${nettyNow()}")
        }
        nettyMovedOff(server, before)
    }

    /** Netty's connection sends to a peer other than [before]; read on the connection's loop, after the echo that crossed the move. */
    private suspend fun nettyMovedOff(
        server: NettyQuicEchoServer,
        before: List<NettyQuicEchoServer.NettyPeer>,
    ) {
        val peers = server.peersOnTheirLoops()
        assertTrue(peers.size == 1 && peers != before, "Netty never moved the connection off $before: peers $peers\n${nettyNow()}")
    }

    private suspend fun eventually(
        what: suspend () -> String,
        condition: () -> Boolean,
    ) {
        withTimeoutOrNull(MOVE_WAIT) { while (!condition()) delay(POLL) }
        // The message is built only when the wait ran out: it asks Netty and the kernel.
        if (!condition()) fail(what())
    }

    private fun certificate(name: String): File =
        File(assertNotNull(this::class.java.classLoader.getResource("certs/$name"), "certs/$name is not on the test classpath").toURI())

    private companion object {
        val ALPN = ApplicationProtocol("test")
        const val NETTY_DEFAULT_ID_LIMIT = 2L
        const val CLIENT_ID_LIMIT = 4L
        const val ROOMY_ID_LIMIT = 8L
        const val STOCK_LIMIT = 4L
        const val MOVES_PAST_THE_LIMIT = 6
        const val ECHO_BYTES = 1_000
        const val AFTER_MOVE_BYTES = 64 * 1024
        const val MID_STREAM_BYTES = 1024 * 1024
        const val MOVE_AFTER = 64 * 1024

        /** A datagram this long carries stream data: acknowledgements and probes are far shorter. */
        const val DATA_SIZED = 1000

        /** More than three PTOs of the 30 ms round trip: what the client used to wait before closing the left socket. */
        val PAST_THE_OLD_BOUND = 500.milliseconds
        val WARM = Random(0).nextBytes(500)
        val POLL = 10.milliseconds

        val CLIENT_OPTIONS =
            QuicClientOptions.Default
                .withApplicationProtocols(listOf(ALPN))
                .withCertificateCheck(QuicCertificateCheck.Skipped)
                .withIdleTimeout((IdleTimeout.After.of(30.seconds) as IdleTimeout.After.Made.Ok).timeout)
                .withActiveConnectionIdLimit(CLIENT_ID_LIMIT)
    }
}

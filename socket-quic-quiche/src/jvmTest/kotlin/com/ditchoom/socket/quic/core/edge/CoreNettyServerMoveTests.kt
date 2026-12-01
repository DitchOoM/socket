package com.ditchoom.socket.quic.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.socket.quic.NettyQuicEchoServer
import com.ditchoom.socket.quic.PathDelayRelay
import com.ditchoom.socket.quic.QuicError
import com.ditchoom.socket.quic.QuicOptions
import com.ditchoom.socket.quic.loadQuicheApi
import com.ditchoom.socket.quic.skipOnMissingNativeLib
import io.netty.handler.codec.quic.QuicPathEvent
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.net.InetSocketAddress
import kotlin.random.Random
import kotlin.test.Ignore
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * A core client moving by its route against a QUIC server this library did not write (Netty's QUIC codec, stock quiche
 * underneath): every other move test has this library on both ends, so a mistake the client and the server share would
 * pass them all. Netty's quiche links one of the client's ids to each path it answered on and frees none on its own.
 */
class CoreNettyServerMoveTests {
    /**
     * A stream opened before the move carries on byte-exact after it, and Netty follows the client to its new address.
     * The move is made with nothing of the stream in flight: what the server sent on the path the client left, it does
     * not resend once that socket is gone.
     */
    @Test
    fun aStreamOpenedBeforeAMoveStaysByteExactAfterItAgainstANettyServer() =
        netty(NETTY_DEFAULT_ID_LIMIT) { server ->
            val mover = RouteMover()
            val client = connectMoving(mover, server.port, CLIENT_OPTIONS, api = loadQuicheApi(), factory = BufferFactory.Default)
            val stream = client.connection.openStream()
            assertContentEquals(WARM, echoOver(stream, WARM))
            val before = server.peers()

            mover.move()
            client.awaitMigrations(1)
            val payload = Random(1).nextBytes(AFTER_MOVE_BYTES)
            assertContentEquals(payload, echoOver(stream, payload), "every byte written after the move came back, in order")

            eventually({ "Netty never reported the move: ${server.pathEvents()}" }) {
                server.pathEvents().any { it is QuicPathEvent.PeerMigrated }
            }
            eventually({ "Netty never moved the connection off $before: peers ${server.peers()}" }) {
                server.peers().size == 1 && server.peers() != before
            }
            client.connection.close(QuicError.NoError)
        }

    /** A stream with its bytes in flight when the client moves comes back byte-exact, and Netty follows the client. */
    @Ignore // PENDING the left socket's bounded receive-only drain: red until then (Netty's in-flight data dies with the socket).
    @Test
    fun aStreamStaysByteExactAcrossAMoveAgainstANettyServer() = movesMidStream(Duration.ZERO)

    /** The same with 15 ms each way: a packet sent on the old path is still in flight when the client moves. */
    @Ignore // PENDING the left socket's bounded receive-only drain: red until then (Netty's in-flight data dies with the socket).
    @Test
    fun aStreamStaysByteExactAcrossAMoveAgainstANettyServerOnAPathWithARoundTripTime() = movesMidStream(15.milliseconds)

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
            withTimeoutOrNull(MOVE_WAIT) { while ("Abandoned" !in client.pathMarks()) delay(POLL) }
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
            val client = connectMoving(mover, server.port, CLIENT_OPTIONS, api = loadQuicheApi(), factory = BufferFactory.Default)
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
        val client = connectMoving(mover, server.port, CLIENT_OPTIONS, api = loadQuicheApi(), factory = BufferFactory.Default)
        assertContentEquals(WARM, echoOver(client.connection.openStream(), WARM))
        for (move in 1..moves) {
            val before = server.peers()
            mover.move()
            client.awaitMigrations(move)
            val payload = Random(move).nextBytes(ECHO_BYTES)
            assertContentEquals(payload, echoOver(client.connection.openStream(), payload), "the echo after move $move")
            eventually({ "Netty never followed move $move: peers ${server.peers()}, before $before" }) {
                server.peers().size == 1 && server.peers() != before
            }
        }
        return client
    }

    private fun movesMidStream(oneWay: Duration) =
        netty(NETTY_DEFAULT_ID_LIMIT) { server ->
            val relay = if (oneWay > Duration.ZERO) PathDelayRelay(InetSocketAddress("127.0.0.1", server.port), oneWay) else null
            try {
                val mover = RouteMover()
                val port = relay?.port ?: server.port
                val client = connectMoving(mover, port, CLIENT_OPTIONS, api = loadQuicheApi(), factory = BufferFactory.Default)
                assertContentEquals(WARM, echoOver(client.connection.openStream(), WARM))
                val before = server.peers()

                val payload = Random(1).nextBytes(AFTER_MOVE_BYTES)
                val stream = client.connection.openStream()
                val echo = async { echoOver(stream, payload) }
                mover.move()
                client.awaitMigrations(1)
                assertContentEquals(payload, withTimeout(MOVE_WAIT) { echo.await() }, "every byte written came back, in order")

                eventually({ "Netty never reported the move: ${server.pathEvents()}" }) {
                    server.pathEvents().any { it is QuicPathEvent.PeerMigrated }
                }
                eventually({ "Netty never moved the connection off $before: peers ${server.peers()}" }) {
                    server.peers().size == 1 && server.peers() != before
                }
                assertContentEquals(WARM, echoOver(client.connection.openStream(), WARM), "a stream on the new path")
                client.connection.close(QuicError.NoError)
            } finally {
                relay?.close()
            }
        }

    private fun netty(
        idLimit: Long,
        body: suspend kotlinx.coroutines.CoroutineScope.(NettyQuicEchoServer) -> Unit,
    ) = runBlocking {
        skipOnMissingNativeLib(CoreNettyServerMoveTests::class) {
            NettyQuicEchoServer(certificate("cert.crt"), certificate("cert.key"), ALPN, idLimit).use { server -> body(server) }
        }
    }

    private suspend fun eventually(
        what: () -> String,
        condition: () -> Boolean,
    ) {
        withTimeoutOrNull(MOVE_WAIT) { while (!condition()) delay(POLL) }
        assertTrue(condition(), what())
    }

    private fun certificate(name: String): File =
        File(assertNotNull(this::class.java.classLoader.getResource("certs/$name"), "certs/$name is not on the test classpath").toURI())

    private companion object {
        const val ALPN = "test"
        const val NETTY_DEFAULT_ID_LIMIT = 2L
        const val CLIENT_ID_LIMIT = 4L
        const val ROOMY_ID_LIMIT = 8L
        const val STOCK_LIMIT = 4L
        const val MOVES_PAST_THE_LIMIT = 6
        const val ECHO_BYTES = 1_000
        const val AFTER_MOVE_BYTES = 64 * 1024
        val WARM = Random(0).nextBytes(500)
        val POLL = 10.milliseconds

        val CLIENT_OPTIONS =
            QuicOptions(
                alpnProtocols = listOf(ALPN),
                verifyPeer = false,
                idleTimeout = 30.seconds,
                activeConnectionIdLimit = CLIENT_ID_LIMIT,
            )
    }
}

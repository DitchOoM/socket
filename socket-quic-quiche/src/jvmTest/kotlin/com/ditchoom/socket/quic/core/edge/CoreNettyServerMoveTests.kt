package com.ditchoom.socket.quic.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.socket.quic.NettyQuicEchoServer
import com.ditchoom.socket.quic.QuicError
import com.ditchoom.socket.quic.QuicOptions
import com.ditchoom.socket.quic.loadQuicheApi
import com.ditchoom.socket.quic.skipOnMissingNativeLib
import io.netty.handler.codec.quic.QuicPathEvent
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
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

    /**
     * More moves than the client's own `active_connection_id_limit`, against a server that allows eight ids: each path the
     * client left holds one of the client's ids at the server until the client pushes it out (RFC 9000 §5.1.2).
     */
    @Test
    fun theClientKeepsMovingPastItsConnectionIdLimitAgainstANettyServer() =
        netty(ROOMY_ID_LIMIT) { server ->
            val mover = RouteMover()
            val client = connectMoving(mover, server.port, CLIENT_OPTIONS, api = loadQuicheApi(), factory = BufferFactory.Default)
            assertContentEquals(WARM, echoOver(client.connection.openStream(), WARM))
            for (move in 1..MOVES_PAST_THE_LIMIT) {
                val before = server.peers()
                mover.move()
                client.awaitMigrations(move)
                val payload = Random(move).nextBytes(ECHO_BYTES)
                assertContentEquals(payload, echoOver(client.connection.openStream(), payload), "the echo after move $move")
                eventually({ "Netty never followed move $move: peers ${server.peers()}, before $before" }) {
                    server.peers().size == 1 && server.peers() != before
                }
            }
            client.connection.close(QuicError.NoError)
        }

    /**
     * Against a server with room for two paths (Netty's default `active_connection_id_limit`), the first move lands, and a
     * second the server cannot admit leaves the connection on the path it has, echoing.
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

            mover.move()
            val payload = Random(2).nextBytes(ECHO_BYTES)
            assertContentEquals(payload, echoOver(client.connection.openStream(), payload), "the echo after the second move")
            assertEquals(EdgeEnd.Open, client.connection.end(), "the connection lives: ${client.pathMarks()}")
            client.connection.close(QuicError.NoError)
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

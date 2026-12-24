package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.quic.QuicError
import com.ditchoom.quic.quiche.core.demux.withCoreEchoServer
import com.ditchoom.quic.quiche.core.testing.RealClock
import com.ditchoom.quic.quiche.core.testing.RealTime
import com.ditchoom.testkit.flight.recordedBlocking
import kotlinx.coroutines.async
import kotlinx.coroutines.withTimeout
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals

private val realClock = RealClock(RealTime.LoopbackSocket)

/**
 * A route-driven move on each platform's own sockets and its own quiche: the route to the peer leaves from another
 * address, the client opens a socket there, the path is validated, and the connection migrates with a stream's bytes in
 * flight. It runs wherever the core suites run: the JVM, Android and every Kotlin/Native target. The move is looked for
 * once the echo is back, so the client's flight ring must hold the whole echo ([MOVE_FLIGHT]).
 */
class CoreRouteMoveTests {
    @Test
    fun aStreamEchoedAcrossARouteDrivenMoveComesBackWhole() =
        recordedBlocking {
            withCoreEchoServer(realClock) { server ->
                val mover = RouteMover()
                val client = connectMoving(realClock, mover, server.port)
                val warm = Random(1).nextBytes(WARM_BYTES)
                assertContentEquals(warm, echoOver(client.connection.openStream(), warm))

                val payload = Random(2).nextBytes(IN_FLIGHT_BYTES)
                val stream = client.connection.openStream()
                val echo = async { echoOver(stream, payload) }
                mover.move()
                assertContentEquals(payload, withTimeout(MOVE_WAIT) { echo.await() }, "the stream in flight across the move")
                client.awaitMigrations(1)

                val after = Random(3).nextBytes(WARM_BYTES)
                assertContentEquals(after, echoOver(client.connection.openStream(), after), "a stream opened on the new path")
                client.connection.close(QuicError.NoError)
            }
        }

    private companion object {
        const val WARM_BYTES = 500
        const val IN_FLIGHT_BYTES = 256 * 1024
    }
}

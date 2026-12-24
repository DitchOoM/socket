package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.quic.QuicError
import com.ditchoom.quic.quiche.PathKey
import com.ditchoom.quic.quiche.core.demux.withCoreEchoServer
import com.ditchoom.quic.quiche.core.testing.RealClock
import com.ditchoom.quic.quiche.core.testing.RealTime
import com.ditchoom.quic.quiche.core.udp.Beside
import com.ditchoom.quic.quiche.core.udp.DatagramBatchIo
import com.ditchoom.quic.quiche.core.udp.SocketClosed
import com.ditchoom.quic.quiche.core.udp.SocketPin
import com.ditchoom.quic.quiche.core.udp.SocketTicket
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.testsuite.quic.skipOnMissingNativeLib
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.concurrent.Volatile
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds

private val realClock = RealClock(RealTime.ToConvert)

/**
 * A move whose new socket never finishes opening, as a Network.framework connection that stays `waiting` does (its io
 * answers [Beside.Arriving] while the connection starts): the loop never waits on it, so the socket the connection has
 * carries every echo meanwhile; the next move asks the io again, which lets the pending one go
 * ([DatagramBatchIo.openBeside]), and a close closes the io with it.
 */
class CoreMoveOpenPendingTests {
    /** A client io whose second socket, while [hold] is set, is being made for ever. */
    private class OpenNeverSettles(
        private val real: DatagramBatchIo,
    ) : DatagramBatchIo by real {
        @Volatile var hold = true

        @Volatile var pending = 0

        @Volatile var closed = 0

        override fun openBeside(
            bind: PathKey,
            ticket: SocketTicket,
            pin: SocketPin,
        ): Beside =
            if (hold) {
                pending++
                Beside.Arriving
            } else {
                real.openBeside(bind, ticket, pin)
            }

        override fun settleBeside(): Beside = if (hold) Beside.Arriving else real.settleBeside()

        override fun close(): SocketClosed {
            closed++
            return real.close()
        }
    }

    @Test
    fun theSocketTheConnectionHasCarriesWhileAMovesOpenIsPendingAndTheNextMoveLands() =
        quiche {
            withCoreEchoServer(realClock) { server ->
                val mover = RouteMover()
                lateinit var io: OpenNeverSettles
                val client =
                    connectMoving(realClock, mover, server.port, wrapIo = {
                        OpenNeverSettles(it).also { wrapped ->
                            io = wrapped
                        }
                    })
                assertContentEquals(WARM, echoOver(client.connection.openStream(), WARM))

                mover.move()
                awaitPending(io)
                repeat(ECHOES_WHILE_PENDING) { n ->
                    val payload = Random(n).nextBytes(ECHO_BYTES)
                    assertContentEquals(payload, echoOver(client.connection.openStream(), payload), "echo $n while the open was pending")
                }
                assertTrue("Migrated" !in client.pathMarks(), "nothing migrated onto a socket that never opened: ${client.pathMarks()}")

                io.hold = false
                mover.move()
                client.awaitMigrations(1)
                assertContentEquals(WARM, echoOver(client.connection.openStream(), WARM), "the echo after the move that landed")
                client.connection.close(QuicError.NoError)
            }
        }

    @Test
    fun aCloseWhileAMovesOpenIsPendingEndsTheConnectionAndLetsTheOpenGo() =
        quiche {
            withCoreEchoServer(realClock) { server ->
                val mover = RouteMover()
                lateinit var io: OpenNeverSettles
                val client =
                    connectMoving(realClock, mover, server.port, wrapIo = {
                        OpenNeverSettles(it).also { wrapped ->
                            io = wrapped
                        }
                    })
                assertContentEquals(WARM, echoOver(client.connection.openStream(), WARM))
                mover.move()
                awaitPending(io)

                client.connection.closeNow(QuicError.NoError)
                withTimeoutOrNull(MOVE_WAIT) { while (client.loop.connections.value() != 0L) delay(POLL) }
                assertEquals(0L, client.loop.connections.value(), "the closed connection left its loop")
                assertEquals(1, io.closed, "the io, the open it was making included, was closed with the connection")
            }
        }

    private suspend fun awaitPending(io: OpenNeverSettles) {
        withTimeoutOrNull(MOVE_WAIT) { while (io.pending == 0) delay(POLL) }
        assertEquals(1, io.pending, "the move asked for a socket")
    }

    private fun quiche(test: suspend () -> Unit) = recordedBlocking { skipOnMissingNativeLib(CoreMoveOpenPendingTests::class) { test() } }

    private companion object {
        const val ECHOES_WHILE_PENDING = 10
        const val ECHO_BYTES = 600
        val WARM = Random(0).nextBytes(500)
        val POLL = 10.milliseconds
    }
}

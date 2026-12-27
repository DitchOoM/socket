package com.ditchoom.quic.quiche.core.testing

import java.net.BindException
import java.net.InetSocketAddress
import java.nio.channels.DatagramChannel
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds

/**
 * [EchoClient] against an echo that loses or holds the datagrams it is told to: the round trips still finish, and the
 * window says it sent again. Each run is bounded from outside, so a client that waits without bound fails here instead
 * of hanging the suite, as the loop allocation gate's blocking read once did for seven minutes.
 */
class EchoClientTests {
    @Test
    fun aDatagramLostOnTheWayIsSentAgainAndTheWindowSaysSo() =
        against(Script(lose = setOf(3))) { client ->
            // At least the lost one: on a loaded host another echo may take longer than the client's bound and be asked for again.
            val again = assertIs<EchoWindow.Resent>(client.echoes(10)).datagrams
            assertEquals(10 + again, client.sent)
            assertTrue(client.received in 10 until client.sent, "one datagram never came back: $client")
        }

    @Test
    fun aHeldDatagramsEchoEndsItsRoundTripAndTheResentOnesEchoIsDroppedAsLate() =
        against(Script(hold = setOf(3))) { client ->
            val again = assertIs<EchoWindow.Resent>(client.echoes(10)).datagrams
            assertEquals(10 + again, client.sent)
            assertTrue(client.held >= 1, "the held echo ended its round trip: $client")
            assertTrue(client.late >= 1, "the echo of the one sent again came after it: $client")
        }

    @Test
    fun anEchoThatNeverComesBackFailsAsLostAfterEveryAttempt() =
        against(Script(lose = (1..3).toSet()), attempts = 3) { client ->
            val lost = assertFailsWith<EchoLost> { client.echoes(1) }
            assertEquals(1, lost.sequence)
            assertEquals(3, client.sent)
            assertEquals(0, client.received)
        }

    /** The state of run 51832315917, made by hand: a channel connected to its own address answers itself. */
    @Test
    fun aClientWhoseAddressIsItsEchosIsRefusedBeforeItsDatagramsAnswerThemselves() {
        DatagramChannel.open().bind(InetSocketAddress("127.0.0.1", 0)).use { own ->
            own.connect(own.localAddress)
            val refused = assertFailsWith<IllegalStateException> { EchoClient(own) }
            assertTrue(refused.message.orEmpty().contains("its echo's"), refused.message)
        }
    }

    @Test
    fun aClientMadeBesideAnEchoHoldsAnotherPortOnTheEchosAddress() {
        DatagramChannel.open().bind(InetSocketAddress("127.0.0.1", 0)).use { echo ->
            val address = echo.localAddress as InetSocketAddress
            EchoClient.connectedTo(DatagramChannel.open(), address).use { channel ->
                val own = channel.localAddress as InetSocketAddress
                assertEquals(address.address, own.address)
                assertNotEquals(address.port, own.port)
                // The kernel's rule the factory leans on: the echo's address is in use for a socket bound to it.
                assertFailsWith<BindException> { DatagramChannel.open().use { it.bind(address) } }
            }
        }
    }

    private fun against(
        script: Script,
        attempts: Int = 20,
        body: (EchoClient) -> Unit,
    ) {
        val echo = ScriptedEcho(script)
        val channel = EchoClient.connectedTo(DatagramChannel.open(), echo.address)
        val client = EchoClient(channel, bound = BOUND, attempts = attempts)
        try {
            CompletableFuture.runAsync { body(client) }.get(ScriptedEcho.RUN_LIMIT_SECONDS, TimeUnit.SECONDS)
        } catch (wrapped: ExecutionException) {
            throw wrapped.cause ?: wrapped
        } finally {
            echo.close()
            client.close()
            channel.close()
        }
    }

    private companion object {
        val BOUND = 50.milliseconds
    }
}

package com.ditchoom.quic.quiche.core.testing

import java.nio.channels.DatagramChannel
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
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
            assertEquals(EchoWindow.Resent(1), client.echoes(10))
            assertEquals(11, client.sent)
            assertEquals(10, client.received)
        }

    @Test
    fun aHeldDatagramsEchoEndsItsRoundTripAndTheResentOnesEchoIsDroppedAsLate() =
        against(Script(hold = setOf(3))) { client ->
            assertEquals(EchoWindow.Resent(1), client.echoes(10))
            assertEquals(1, client.held)
            assertEquals(1, client.late)
            assertEquals(EchoWindow.Clean, client.echoes(5))
        }

    @Test
    fun anEchoThatNeverComesBackFailsAsLostAfterEveryAttempt() =
        against(Script(lose = (1..3).toSet()), attempts = 3) { client ->
            val lost = assertFailsWith<EchoLost> { client.echoes(1) }
            assertEquals(1, lost.sequence)
            assertEquals(3, client.sent)
            assertEquals(0, client.received)
        }

    private fun against(
        script: Script,
        attempts: Int = 20,
        body: (EchoClient) -> Unit,
    ) {
        val echo = ScriptedEcho(script)
        val channel = DatagramChannel.open().connect(echo.address)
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

@file:OptIn(ExperimentalDatagramApi::class)

package com.ditchoom.quic.quiche.core.testing

import com.ditchoom.address.Dial
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.transport.ExperimentalDatagramApi
import com.ditchoom.udp.UdpSocket
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * [DatagramEchoes] over a connected UDP channel against an echo that loses or holds the datagram it is told to: the
 * watcher sends it again, the round trips finish, and the window says it sent again.
 */
class DatagramEchoesTests {
    @Test
    fun aDatagramLostOnTheWayIsSentAgainAndTheWindowSaysSo() =
        against(Script(lose = setOf(3))) { echoes ->
            val mark = echoes.mark()
            repeat(10) { echoes.echo() }
            assertEquals(EchoWindow.Resent(1), echoes.since(mark))
            val after = echoes.mark()
            repeat(5) { echoes.echo() }
            assertEquals(EchoWindow.Clean, echoes.since(after))
        }

    @Test
    fun aHeldDatagramsEchoEndsItsRoundTripAndTheResentOnesEchoIsDropped() =
        against(Script(hold = setOf(3))) { echoes ->
            val mark = echoes.mark()
            repeat(10) { echoes.echo() }
            assertEquals(EchoWindow.Resent(1), echoes.since(mark))
            assertEquals("10 round trips, 1 datagrams sent again, 1 late echoes dropped", echoes.toString())
        }

    private fun against(
        script: Script,
        body: suspend (DatagramEchoes) -> Unit,
    ) = recordedBlocking {
        ScriptedEcho(script).use { echo ->
            val channel = UdpSocket.connect(Dial("127.0.0.1", echo.address.port))
            try {
                DatagramEchoes(channel, PAYLOAD, bound = 50.milliseconds).use { echoes ->
                    withTimeout(ScriptedEcho.RUN_LIMIT_SECONDS.seconds) { body(echoes) }
                }
            } finally {
                channel.close()
            }
        }
    }

    private companion object {
        const val PAYLOAD = 64
    }
}

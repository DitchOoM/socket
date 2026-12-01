package com.ditchoom.socket.quic

import com.ditchoom.socket.quic.core.testing.platformTlsConfig
import com.ditchoom.socket.udp.UdpSocket
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assume.assumeTrue
import java.net.InetSocketAddress
import java.nio.channels.DatagramChannel
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.seconds

/**
 * A stream outlives an active migration of its connection (RFC 9000 §9), asked of the core connection's parts: onto a
 * fresh port of the address it is on, and onto a loopback alias. The JVM twin of the device tests
 * `AndroidQuicConnectivityTests.streamSurvivesActiveMigration` and
 * `AndroidQuicLoopbackTests.streamSurvivesActiveMigrationToLoopbackAlias`, which run the same [echoAcrossAMove].
 */
class CoreActiveMoveEchoTests {
    private val options = QuicOptions(alpnProtocols = listOf("test"), verifyPeer = false, idleTimeout = 10.seconds)

    @Test
    fun aStreamEchoesAcrossAMoveToAFreshPort() =
        runBlocking(Dispatchers.IO) {
            withEchoListener(LOOPBACK, platformTlsConfig(), options) { port ->
                assertMovedAndEchoed(echoAcrossAMove(LOOPBACK, port, options, ::wildcardOf))
            }
        }

    @Test
    fun aStreamEchoesAcrossAMoveToALoopbackAlias() =
        runBlocking(Dispatchers.IO) {
            assumeTrue("the loopback alias $ALIAS is not bindable here", aliasBindable())
            val alias = UdpSocket.resolve(ALIAS, 0).toPathKey()
            withEchoListener(ANY, platformTlsConfig(), options) { port ->
                assertMovedAndEchoed(echoAcrossAMove(LOOPBACK, port, options) { alias })
            }
        }

    private fun assertMovedAndEchoed(echo: MoveEcho) {
        assertEquals("before", echo.before)
        assertIs<MoveOutcome.Moved>(echo.outcome, echo.outcome.describe())
        assertEquals("after", echo.after, "the stream did not round-trip after the move")
    }

    private fun aliasBindable(): Boolean =
        try {
            DatagramChannel.open().use { it.bind(InetSocketAddress(ALIAS, 0)) }
            true
        } catch (_: java.io.IOException) {
            false
        }

    private companion object {
        const val LOOPBACK = "127.0.0.1"
        const val ALIAS = "127.0.0.2"
        const val ANY = "0.0.0.0"
    }
}

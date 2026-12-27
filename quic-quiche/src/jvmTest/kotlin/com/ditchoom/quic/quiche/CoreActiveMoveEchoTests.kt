package com.ditchoom.quic.quiche

import com.ditchoom.address.Host
import com.ditchoom.address.Port
import com.ditchoom.outcome.getOrElse
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.QuicOptions
import com.ditchoom.quic.describe
import com.ditchoom.quic.quiche.core.testing.platformTlsConfig
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.testkit.skip.SkipGate
import com.ditchoom.testkit.skip.SkipReason
import com.ditchoom.testkit.skip.recordSkip
import com.ditchoom.transport.tls.ApplicationProtocol
import com.ditchoom.transport.tls.CertificateCheck
import com.ditchoom.udp.UdpSocket
import kotlinx.coroutines.Dispatchers
import org.junit.Assume.assumeTrue
import java.net.InetSocketAddress
import java.nio.channels.DatagramChannel
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.fail
import kotlin.time.Duration.Companion.seconds

/**
 * A stream outlives an active migration of its connection (RFC 9000 §9), asked of the core connection's parts: onto a
 * fresh port of the address it is on, and onto a loopback alias. The JVM twin of the device tests
 * `AndroidQuicConnectivityTests.streamSurvivesActiveMigration` and
 * `AndroidQuicLoopbackTests.streamSurvivesActiveMigrationToLoopbackAlias`, which run the same [echoAcrossAMove].
 */
class CoreActiveMoveEchoTests {
    private val options =
        QuicOptions.Default
            .withApplicationProtocols(listOf(ApplicationProtocol("test")))
            .withCertificateCheck(CertificateCheck.Skipped)
            .withIdleTimeout((IdleTimeout.After.of(10.seconds) as IdleTimeout.After.Made.Ok).timeout)

    @Test
    fun aStreamEchoesAcrossAMoveToAFreshPort() =
        recordedBlocking(Dispatchers.IO) {
            withEchoListener(LOOPBACK, platformTlsConfig(), options) { port ->
                assertMovedAndEchoed(echoAcrossAMove(LOOPBACK, port, options, ::wildcardOf))
            }
        }

    @Test
    fun aStreamEchoesAcrossAMoveToALoopbackAlias() =
        recordedBlocking(Dispatchers.IO) {
            if (!aliasBindable()) return@recordedBlocking aliasMissing()
            val alias =
                UdpSocket
                    .resolve(Host(ALIAS), Port(1))
                    .getOrElse { error("$it") }
                    .toPathKey()
                    .copy(port = 0)
            withEchoListener(ANY, platformTlsConfig(), options) { port ->
                assertMovedAndEchoed(echoAcrossAMove(LOOPBACK, port, options) { alias })
            }
        }

    private fun assertMovedAndEchoed(echo: MoveEcho) {
        assertEquals("before", echo.before)
        assertIs<MoveOutcome.Moved>(echo.outcome, echo.outcome.describe())
        assertEquals("after", echo.after, "the stream did not round-trip after the move")
    }

    /**
     * Records the skip of a host without the alias. A lane that provisions it (`QUIC_LOOPBACK_ALIAS_PROVISIONED=1`) or
     * requires the migration tests to run (`QUIC_MIGRATION_REQUIRE_RUN=1`) fails instead, naming the switch.
     */
    private fun aliasMissing() {
        recordSkip(
            CoreActiveMoveEchoTests::class,
            SkipReason.HostBehaviourDiffers("the loopback alias $ALIAS is not bindable on this host"),
            SkipGate.HostCannotProvideIt("a bindable $ALIAS loopback alias"),
        )
        val promised = listOf(ALIAS_PROVISIONED, MIGRATION_REQUIRE_RUN).filter { System.getenv(it) == "1" }
        if (promised.isNotEmpty()) {
            fail("$ALIAS is not bindable, but ${promised.joinToString { "$it=1" }} says this lane provides it: its alias step is broken")
        }
        assumeTrue("the loopback alias $ALIAS is not bindable here", false)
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
        const val ALIAS_PROVISIONED = "QUIC_LOOPBACK_ALIAS_PROVISIONED"
        const val MIGRATION_REQUIRE_RUN = "QUIC_MIGRATION_REQUIRE_RUN"
    }
}

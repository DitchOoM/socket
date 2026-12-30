package com.ditchoom.quic.quiche

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.ditchoom.address.Host
import com.ditchoom.address.Port
import com.ditchoom.outcome.getOrElse
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.describe
import com.ditchoom.quic.forServer
import com.ditchoom.quic.trust.QuicCertificateCheck
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.testsuite.quic.skipOnMissingNativeLib
import com.ditchoom.transport.tls.ApplicationProtocol
import com.ditchoom.udp.UdpSocket
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withTimeout
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.net.InetSocketAddress
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.seconds

/**
 * In-process **server-role** active-migration coverage on the Android/JNI runtime: both ends in one process on the core
 * over loopback, no docker, no root, no [NetworkControl]. What the shared server suites ([AndroidQuicServerTests] /
 * [AndroidQuicServerLifecycleTests]) do not cover is active connection migration (RFC 9000 §9), which stays a loopback
 * test here. The server needs a real TLS cert chain + key on disk, supplied by [AndroidTestCerts] (bundled certs
 * extracted to the instrumentation cache dir).
 */
@RunWith(AndroidJUnit4::class)
class AndroidQuicLoopbackTests {
    private val testQuicOptions =
        QuicClientOptions.Default
            .withApplicationProtocols(listOf(ApplicationProtocol("test")))
            .withCertificateCheck(QuicCertificateCheck.Skipped)
            .withIdleTimeout((IdleTimeout.After.of(10.seconds) as IdleTimeout.After.Made.Ok).timeout)

    /** Verify 127.0.0.2 is bindable (Linux/Android: yes by default for 127.0.0.0/8). */
    private fun assumeLoopbackAliasBindable() {
        try {
            java.nio.channels.DatagramChannel
                .open()
                .use { it.bind(InetSocketAddress("127.0.0.2", 0)) }
        } catch (e: Exception) {
            assumeTrue("Loopback alias 127.0.0.2 not bindable: ${e.message}", false)
        }
    }

    /**
     * Active migration (RFC 9000 §9) against an in-process server, the same [echoAcrossAMove] as
     * `CoreActiveMoveEchoTests.aStreamEchoesAcrossAMoveToALoopbackAlias` on the JVM: the client connects on 127.0.0.1,
     * its connection's parts move it onto 127.0.0.2, and the stream must still round-trip. Exercises both ends (the
     * client's JNI move and the server's per-source path routing) in one Android process.
     */
    @Test
    fun streamSurvivesActiveMigrationToLoopbackAlias() =
        recordedBlocking(Dispatchers.IO) {
            assumeLoopbackAliasBindable()
            skipOnMissingNativeLib(AndroidQuicLoopbackTests::class) {
                withTimeout(20.seconds) {
                    val alias =
                        UdpSocket
                            .resolve(Host("127.0.0.2"), Port(1))
                            .getOrElse { error("$it") }
                            .toPeerKey()
                            .withPort(0)
                    val echo =
                        withEchoListener("0.0.0.0", AndroidTestCerts.tlsConfig, testQuicOptions.forServer()) { port ->
                            echoAcrossAMove("127.0.0.1", port, testQuicOptions) { alias }
                        }
                    assertEquals("before", echo.before)
                    assertIs<MoveOutcome.Moved>(echo.outcome, echo.outcome.describe())
                    assertEquals("after", echo.after, "stream did not round-trip after migration")
                }
            }
        }
}

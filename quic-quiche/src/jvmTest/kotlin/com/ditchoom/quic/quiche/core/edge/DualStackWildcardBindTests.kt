package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.address.BindTo
import com.ditchoom.address.IpAddress
import com.ditchoom.address.LocalPort
import com.ditchoom.address.Port
import com.ditchoom.leakkit.leakedMemory
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.QuicServe
import com.ditchoom.quic.QuicSocketFault
import com.ditchoom.quic.forServer
import com.ditchoom.quic.quiche.core.testing.platformTlsConfig
import com.ditchoom.quic.quiche.serveQuicOnCore
import com.ditchoom.quic.trust.QuicCertificateCheck
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.testsuite.quic.skipOnMissingNativeLib
import com.ditchoom.transport.tls.ApplicationProtocol
import java.net.InetSocketAddress
import java.net.StandardProtocolFamily
import java.nio.channels.DatagramChannel
import kotlin.test.Test
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.seconds

/**
 * A serve on the dual-stack wildcard `::` owns both halves of its port. On Darwin a dual-stack bind succeeds on a port
 * whose IPv4 half an `AF_INET` wildcard socket already holds, and that socket, not the server, then receives every
 * IPv4 datagram (#450, PR #535): the serve must answer that the port is taken instead of serving deaf to IPv4.
 */
class DualStackWildcardBindTests {
    @Test
    fun aServeOnThePortOfAnIpv4WildcardHolderIsRefusedNotDeaf(): Unit = refusedWhileHeld("::")

    @Test
    fun aServeOnTheIpv4WildcardOfAHeldPortIsRefusedNotDeaf(): Unit = refusedWhileHeld("0.0.0.0")

    private fun refusedWhileHeld(host: String): Unit =
        recordedBlocking {
            skipOnMissingNativeLib(DualStackWildcardBindTests::class) {
                DatagramChannel.open(StandardProtocolFamily.INET).use { holder ->
                    holder.bind(InetSocketAddress("0.0.0.0", 0))
                    val port = (holder.localAddress as InetSocketAddress).port
                    val served =
                        serveQuicOnCore(
                            BindTo.at(IpAddress(host), LocalPort.At(Port(port))),
                            platformTlsConfig(),
                            OPTIONS.forServer(),
                            memory = leakedMemory(),
                        ) { "served" }
                    val failed = assertIs<QuicServe.Failed>(served, "a serve on $host port $port while 0.0.0.0:$port is held")
                    assertIs<QuicSocketFault.OpenRefused>(failed.fault)
                }
            }
        }

    private companion object {
        val OPTIONS =
            QuicClientOptions.Default
                .withApplicationProtocols(listOf(ApplicationProtocol("test")))
                .withCertificateCheck(QuicCertificateCheck.Skipped)
                .withIdleTimeout((IdleTimeout.After.of(10.seconds) as IdleTimeout.After.Made.Ok).timeout)
    }
}

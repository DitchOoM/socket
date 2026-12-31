package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.address.Host
import com.ditchoom.address.HostProblem
import com.ditchoom.address.InvalidHost
import com.ditchoom.address.IpAddress
import com.ditchoom.buffer.toReadBuffer
import com.ditchoom.outcome.getOrElse
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.QuicCloseException
import com.ditchoom.quic.QuicConnectionEnd
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.QuicTlsConfig
import com.ditchoom.quic.quiche.core.demux.loopbackV4
import com.ditchoom.quic.quiche.core.demux.wildcardV4
import com.ditchoom.quic.quiche.core.testing.RealClock
import com.ditchoom.quic.quiche.core.testing.RealTime
import com.ditchoom.testkit.fixtures.pemIdentity
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.testshared.pathOf
import com.ditchoom.transport.ChainFault
import com.ditchoom.transport.PeerCertificateRejection
import com.ditchoom.transport.TrustFailure
import com.ditchoom.transport.tls.CertificateCheck
import com.ditchoom.transport.tls.TrustedRoots
import kotlinx.coroutines.awaitCancellation
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.fail

private val realClock = RealClock(RealTime.LoopbackSocket)

/**
 * What a client with verification on matches the server certificate against. A host name is matched to the DNS names
 * in the certificate, an IP address to the IP addresses in it (RFC 9525 section 6.3), and never the one against the
 * other: `dns-only` holds `localhost` and no address, `ip-san` holds both loopback addresses and no name. Each is its
 * own trust anchor, so the chain verifies and only the name is in question.
 */
class CoreClientIpHostCertificateTests {
    @Test
    fun aHostNameMatchesTheDnsNameOfTheLocalhostCertificate() = connects("localhost", host = "127.0.0.1", serverName = Host("localhost"))

    @Test
    fun anIpv4AddressMatchesTheIpAddressOfTheCertificate() = connects("ip-san", host = "127.0.0.1", serverName = Host("127.0.0.1"))

    @Test
    fun anIpv6AddressMatchesTheIpAddressOfTheCertificate() = connects("ip-san", host = "::1", serverName = Host("::1"), bindIpv6 = true)

    @Test
    fun aBracketedIpv6AddressMatchesTheIpAddressOfTheCertificate() =
        connects("ip-san", host = "::1", serverName = Host("[::1]"), bindIpv6 = true)

    /** A zone names an interface of this host and is no part of the address in a certificate. It is given typed: no host text holds one. */
    @Test
    fun anIpv6AddressWithAZoneIsMatchedWithoutItsZone() =
        connects("ip-san", host = "::1", serverName = Host.Literal(IpAddress("::1%lo0")), bindIpv6 = true)

    @Test
    fun anIpv6AddressWithAZoneByIndexIsMatchedWithoutItsZone() =
        connects("ip-san", host = "::1", serverName = Host.Literal(IpAddress("::1%1")), bindIpv6 = true)

    @Test
    fun aHostTextWithAZoneIsNoHostAndSaysSo() {
        for (text in listOf("::1%lo0", "[::1%lo0]", "[::1%25lo0]")) {
            assertIs<HostProblem.ZoneInText>(assertFailsWith<InvalidHost> { Host(text) }.problem, text)
        }
    }

    @Test
    fun anIpv4AddressIsRefusedByACertificateWithOnlyTheDnsName() = refused("dns-only", host = "127.0.0.1", serverName = Host("127.0.0.1"))

    @Test
    fun aHostNameIsRefusedByACertificateWithOnlyTheIpAddresses() = refused("ip-san", host = "127.0.0.1", serverName = Host("localhost"))

    private fun connects(
        identity: String,
        host: String,
        serverName: Host,
        bindIpv6: Boolean = false,
    ) = recordedBlocking {
        withIdentityServer(identity, bindIpv6) { port, options ->
            val client = connectCore(realClock, port, host = host, identity = serverName, options = options, loops = realClock.loops)
            assertIs<EdgeEnd.Open>(client.connection.end(), "$serverName matches the $identity certificate")
            client.connection.close(QuicError.NoError)
        }
    }

    private fun refused(
        identity: String,
        host: String,
        serverName: Host,
    ) = recordedBlocking {
        withIdentityServer(identity, bindIpv6 = false) { port, options ->
            // BoringSSL's own name check fails the handshake, and says so.
            val end =
                assertFailsWith<QuicCloseException> {
                    connectCore(
                        realClock,
                        port,
                        host = host,
                        identity = serverName,
                        options = options,
                        loops = realClock.loops,
                    )
                }.end
            val chain = assertIs<TrustFailure.Chain>(assertIs<QuicConnectionEnd.Refused.Certificate.Theirs>(end).refusal)
            assertEquals(
                ChainFault.NameMismatch,
                assertIs<PeerCertificateRejection.ChainNotVerified>(chain.rejection).verdict.fault,
                "$serverName does not match the $identity certificate",
            )
        }
    }

    private suspend fun withIdentityServer(
        identity: String,
        bindIpv6: Boolean,
        body: suspend (port: Int, options: QuicClientOptions) -> Unit,
    ) {
        val chain = resource("$identity.crt")
        val tls = QuicTlsConfig.of(pemIdentity(pathOf(chain.absolutePath), pathOf(resource("$identity.key").absolutePath)))
        val options =
            coreTestOptions
                .withCertificateCheck(
                    CertificateCheck.Required.Default.withRoots(
                        TrustedRoots
                            .only(
                                chain.readText().toReadBuffer(),
                            ).getOrElse {
                                fail("$it")
                            },
                    ),
                )
        withCoreServer(realClock, tls = tls, bind = if (bindIpv6) wildcardV4() else loopbackV4(), onConnection = {
            awaitCancellation()
        }) { server ->
            body(server.port, options)
        }
    }

    private fun resource(name: String): java.io.File {
        val url =
            CoreClientIpHostCertificateTests::class.java.classLoader.getResource("certs/$name")
                ?: error("missing test resource certs/$name")
        return java.io.File(url.toURI())
    }
}

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.address.Host
import com.ditchoom.quic.PeerVerification
import com.ditchoom.quic.QuicCloseException
import com.ditchoom.quic.QuicConnectionEnd
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.QuicTlsConfig
import com.ditchoom.quic.quiche.core.demux.loopbackV4
import com.ditchoom.quic.quiche.core.demux.wildcardV4
import com.ditchoom.quic.quiche.core.testing.RealClock
import com.ditchoom.quic.quiche.core.testing.RealTime
import com.ditchoom.testkit.flight.recordedBlocking
import kotlinx.coroutines.awaitCancellation
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs

private val realClock = RealClock(RealTime.LoopbackSocket)

/**
 * What a client with verification on matches the server certificate against. A host name is matched to the DNS names
 * in the certificate, an IP address to the IP addresses in it (RFC 9525 section 6.3), and never the one against the
 * other: `dns-only` holds `localhost` and no address, `ip-san` holds both loopback addresses and no name. Each is its
 * own trust anchor, so the chain verifies and only the name is in question.
 */
class CoreClientIpHostCertificateTests {
    @Test
    fun aHostNameMatchesTheDnsNameOfTheLocalhostCertificate() = connects("localhost", host = "127.0.0.1", serverName = "localhost")

    @Test
    fun anIpv4AddressMatchesTheIpAddressOfTheCertificate() = connects("ip-san", host = "127.0.0.1", serverName = "127.0.0.1")

    @Test
    fun anIpv6AddressMatchesTheIpAddressOfTheCertificate() = connects("ip-san", host = "::1", serverName = "::1", bindIpv6 = true)

    @Test
    fun aBracketedIpv6AddressMatchesTheIpAddressOfTheCertificate() = connects("ip-san", host = "::1", serverName = "[::1]", bindIpv6 = true)

    @Test
    fun anIpv6AddressWithAZoneIsMatchedWithoutItsZone() = connects("ip-san", host = "::1", serverName = "::1%lo0", bindIpv6 = true)

    @Test
    fun aBracketedIpv6AddressWithAZoneIsMatchedWithoutItsZone() =
        connects("ip-san", host = "::1", serverName = "[::1%lo0]", bindIpv6 = true)

    @Test
    fun anIpv4AddressIsRefusedByACertificateWithOnlyTheDnsName() = refused("dns-only", host = "127.0.0.1", serverName = "127.0.0.1")

    @Test
    fun aHostNameIsRefusedByACertificateWithOnlyTheIpAddresses() = refused("ip-san", host = "127.0.0.1", serverName = "localhost")

    private fun connects(
        identity: String,
        host: String,
        serverName: String,
        bindIpv6: Boolean = false,
    ) = recordedBlocking {
        withIdentityServer(identity, bindIpv6) { port, options ->
            val client = connectCore(realClock, port, host = host, identity = Host(serverName), options = options, loops = realClock.loops)
            assertIs<EdgeEnd.Open>(client.connection.end(), "$serverName matches the $identity certificate")
            client.connection.close(QuicError.NoError)
        }
    }

    private fun refused(
        identity: String,
        host: String,
        serverName: String,
    ) = recordedBlocking {
        withIdentityServer(identity, bindIpv6 = false) { port, options ->
            // BoringSSL's own name check fails the handshake: the client ends it with the bad_certificate alert.
            val end =
                assertFailsWith<QuicCloseException> {
                    connectCore(
                        realClock,
                        port,
                        host = host,
                        identity = Host(serverName),
                        options = options,
                        loops = realClock.loops,
                    )
                }.end
            assertEquals(
                QuicConnectionEnd.ByASide.ByLocal(QuicError.CryptoError(BAD_CERTIFICATE)),
                end,
                "$serverName does not match the $identity certificate",
            )
        }
    }

    private suspend fun withIdentityServer(
        identity: String,
        bindIpv6: Boolean,
        body: suspend (port: Int, options: com.ditchoom.quic.QuicOptions) -> Unit,
    ) {
        val chain = resource("$identity.crt")
        val tls = QuicTlsConfig.of(chain.absolutePath, resource("$identity.key").absolutePath)
        val options =
            coreTestOptions
                .withPeerVerification(PeerVerification.Required)
                .withTrustedCaCertificatesPem(listOf(chain.readText()))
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

    private companion object {
        /** TLS `bad_certificate` (RFC 8446 section 6.2). */
        const val BAD_CERTIFICATE = 42
    }
}

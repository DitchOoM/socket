package com.ditchoom.socket

import com.ditchoom.socket.nwhelpers.SocketErrorTypeTls
import kotlinx.cinterop.ExperimentalForeignApi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.seconds

/** A chain Security.framework does not trust is refused with its OSStatus and the trust store, not a message to grep. */
@OptIn(ExperimentalForeignApi::class)
class AppleTlsChainRejectionTests {
    @Test
    fun eachTrustStatusNamesItsFault() {
        fun fault(status: Int) =
            assertIs<ServerCertificateRejection.ChainNotVerified>(
                assertIs<ServerCertificateRejectedException>(
                    NWSocketWrapper.mapSocketException(SocketErrorTypeTls, "TLS error $status", "example.com", status),
                ).rejection,
            ).verdict.fault
        assertEquals(ChainFault.UntrustedIssuer, fault(-9813))
        assertEquals(ChainFault.Expired, fault(-9814))
        assertEquals(ChainFault.NotYetValid, fault(-9815))
        assertEquals(ChainFault.NameMismatch, fault(-9843))
        // A handshake failure that is not the chain's keeps its old type.
        assertIs<SSLProtocolException>(NWSocketWrapper.mapSocketException(SocketErrorTypeTls, "TLS error -9806", "example.com", -9806))
    }

    @Test
    fun anUntrustedChainNamesTheSecTrustStatusAndTheSystemAnchors() =
        runTestNoTimeSkipping(timeout = 60.seconds) {
            if (isRunningInSimulator()) return@runTestNoTimeSkipping
            val server = startAlpnTlsServer(ServerAlpn.Absent)
            try {
                val refused =
                    assertFailsWith<ServerCertificateRejectedException> {
                        ClientSocket.connectTls(
                            server.port,
                            "localhost",
                            TlsConfig.Default,
                            TransportConfig(connectTimeout = 10.seconds),
                        ) { }
                    }
                val chain = assertIs<ServerCertificateRejection.ChainNotVerified>(refused.rejection, "${refused.rejection}")
                assertEquals(ConnectionFailureReason.TlsBadCertificate, refused.reason)
                assertEquals("localhost", chain.serverName)
                // Network.framework reports an untrusted self-signed root as errSSLBadCert, which names no finer fault.
                val status = assertIs<PlatformVerifyError.SecTrust>(chain.verdict.platformError, chain.description)
                assertEquals(-9808, status.code, chain.description)
                assertEquals(ChainFault.Other, chain.verdict.fault, chain.description)
                assertEquals(TrustStoreUsed.SystemAnchors, chain.trustStore)
            } finally {
                server.close()
            }
        }
}

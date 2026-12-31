package com.ditchoom.tcp

import com.ditchoom.address.Dial
import com.ditchoom.address.Dialed
import com.ditchoom.leakkit.leaked
import com.ditchoom.tcp.nwhelpers.SocketErrorTypeTls
import com.ditchoom.transport.ChainFault
import com.ditchoom.transport.PeerCertificateRejection
import com.ditchoom.transport.PlatformVerifyError
import com.ditchoom.transport.TlsFault
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.TransportException
import com.ditchoom.transport.TransportFailure
import com.ditchoom.transport.TrustFailure
import com.ditchoom.transport.TrustStoreUsed
import com.ditchoom.transport.Untrusted
import kotlinx.cinterop.ExperimentalForeignApi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.seconds

/** A chain Security.framework does not trust is refused with its OSStatus and the trust store, not a message to grep. */
@OptIn(ExperimentalForeignApi::class)
class AppleTlsChainRejectionTests {
    @Test
    fun eachTrustStatusNamesItsFault() {
        fun fault(status: Int) =
            assertIs<PeerCertificateRejection.ChainNotVerified>(
                assertIs<TransportFailure.Tls.ServerCertificateRejected>(
                    assertIs<TransportException>(
                        NWSocketWrapper.mapSocketException(
                            SocketErrorTypeTls,
                            "TLS error $status",
                            WhileDialing.To(Dialed.Target(Dial("example.com", 443))),
                            -9808,
                            ChainCheck.Refused(status, TrustStoreUsed.SystemAnchors),
                        ),
                    ).failure,
                ).rejection,
            ).verdict.fault
        assertEquals(ChainFault.UntrustedIssuer, fault(-9813))
        assertEquals(ChainFault.Expired, fault(-9814))
        assertEquals(ChainFault.NotYetValid, fault(-9815))
        assertEquals(ChainFault.NameMismatch, fault(-9843))
        assertEquals(ChainFault.UntrustedIssuer, fault(-67843))
        assertEquals(ChainFault.Expired, fault(-67818))
        assertEquals(ChainFault.NotYetValid, fault(-67819))
        assertEquals(ChainFault.NameMismatch, fault(-67602))
        // A handshake failure that is not the chain's keeps its old type.
        assertIs<TlsFault>(
            assertIs<TransportException>(
                NWSocketWrapper.mapSocketException(
                    SocketErrorTypeTls,
                    "TLS error -9806",
                    WhileDialing.To(Dialed.Target(Dial("example.com", 443))),
                    -9806,
                ),
            ).failure,
        )
    }

    @Test
    fun anUntrustedChainNamesTheSecTrustStatusAndTheSystemAnchors() =
        runTestNoTimeSkipping(timeout = 60.seconds) {
            if (cannotCheckTlsChainHere(AppleTlsChainRejectionTests::class)) return@runTestNoTimeSkipping
            val server = startAlpnTlsServer(ServerAlpn.Absent)
            try {
                val refused =
                    assertIs<Untrusted>(
                        dialFailure(
                            "localhost",
                            server.port,
                            TransportConfig.Default.leaked().withConnectTimeout(10.seconds),
                            tls = TlsConfig.Default,
                        ),
                    )
                val chain =
                    assertIs<PeerCertificateRejection.ChainNotVerified>(
                        assertIs<TrustFailure.Chain>(refused.why, "${refused.why}").rejection,
                        "${refused.why}",
                    )
                assertEquals("localhost", chain.serverName)
                // The status is the one our own check was given, not Network.framework's errSSLBadCert for every refusal: here
                // errSecCertificateValidityPeriodTooLong, the first of the test certificate's faults.
                val status = assertIs<PlatformVerifyError.SecTrust>(chain.verdict.platformError, chain.description)
                assertEquals(-67901, status.code, chain.description)
                assertEquals(ChainFault.Other, chain.verdict.fault, chain.description)
                assertEquals(TrustStoreUsed.SystemAnchors, chain.trustStore)
            } finally {
                server.close()
            }
        }
}

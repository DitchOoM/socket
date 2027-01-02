package com.ditchoom.tcp

import com.ditchoom.leakkit.leaked
import com.ditchoom.outcome.FailureKind
import com.ditchoom.transport.ChainFault
import com.ditchoom.transport.PeerCertificateRejection
import com.ditchoom.transport.PlatformVerifyError
import com.ditchoom.transport.PresentedCertificate
import com.ditchoom.transport.PresentedChain
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.TransportFailure
import com.ditchoom.transport.TrustStoreUsed
import com.ditchoom.transport.assertFailsWithFailure
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * A chain the system's trust store does not reach is refused with the reason, the trust store and the chain, not a bare
 * `CERTIFICATE_VERIFY_FAILED`: alien's linuxX64 TlsConformance reds were a harness root trusted only in the JDK's
 * copies, and the error said nothing of which store was read.
 */
class LinuxTlsChainRejectionTests {
    @Test
    fun anUntrustedChainNamesTheVerifyErrorTheTrustStoreAndTheChain() =
        runTestNoTimeSkipping(timeout = 60.seconds) {
            val server = startAlpnTlsServer(ServerAlpn.Absent)
            try {
                val refused =
                    assertFailsWithFailure<TransportFailure.Tls.ServerCertificateRejected> {
                        val config = TransportConfig.Default.leaked().withConnectTimeout(10.seconds)
                        openOrThrow("127.0.0.1", server.port, config, tls = TlsConfig.Default).closeInBackground()
                    }
                val chain = assertIs<PeerCertificateRejection.ChainNotVerified>(refused.rejection, "${refused.rejection}")
                assertEquals<FailureKind>(FailureKind.notSecure, refused.kind)
                assertEquals("127.0.0.1", chain.serverName)
                assertEquals(ChainFault.UntrustedIssuer, chain.verdict.fault, chain.description)
                // A self-signed leaf: X509_V_ERR_DEPTH_ZERO_SELF_SIGNED_CERT.
                val x509 = assertIs<PlatformVerifyError.X509>(chain.verdict.platformError)
                assertEquals(18, x509.code, x509.description)
                val store = assertIs<TrustStoreUsed.CaFile>(chain.trustStore, chain.trustStore.description)
                assertTrue(store.roots > 0, "the system CA file holds roots: ${store.description}")
                val presented = assertIs<PresentedChain.Certificates>(chain.chain, chain.chain.description)
                assertEquals(listOf(PresentedCertificate("/CN=localhost", "/CN=localhost")), presented.certificates)
                assertTrue(refused.description.contains("/CN=localhost"), "the message names the chain: ${refused.description}")
            } finally {
                server.close()
            }
        }
}

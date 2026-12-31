package com.ditchoom.quic.quiche

import com.ditchoom.buffer.toReadBuffer
import com.ditchoom.outcome.getOrElse
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.transport.tls.CertificateCheck
import com.ditchoom.transport.tls.TrustedRoots
import kotlin.test.Test
import kotlin.test.assertIs
import kotlin.test.fail

/** On Android the system's trust is asked about a chain itself; roots of the caller's own stay BoringSSL's. */
class AndroidAsksTheSystemsTrustTests {
    @Test
    fun theDefaultOptionsAskTheSystem() {
        assertIs<SystemTrust.Judge>(systemTrust)
        assertIs<PlatformChainTrust.AfterHandshake>(platformChainTrust(QuicClientOptions.Default))
    }

    @Test
    fun rootsOfTheCallersOwnAreCheckedInTheHandshake() {
        assertIs<PlatformChainTrust.InHandshake>(
            platformChainTrust(
                QuicClientOptions.Default.withCertificateCheck(
                    CertificateCheck.Required.Default.withRoots(
                        TrustedRoots.only(TrustTestMaterial.NAMED_CERT.toReadBuffer()).getOrElse { fail("$it") },
                    ),
                ),
            ),
        )
    }
}

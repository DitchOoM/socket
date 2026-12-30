package com.ditchoom.quic.quiche

import com.ditchoom.buffer.toReadBuffer
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.trust.QuicCertificateCheck
import com.ditchoom.transport.tls.ClientTrust
import kotlin.test.Test
import kotlin.test.assertIs

/** The shape of an anchor: which side judges a chain is decided before its bytes are read. */
private const val ANCHOR = "-----BEGIN CERTIFICATE-----\n-----END CERTIFICATE-----\n"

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
                    QuicCertificateCheck.Required.Default.withRoots(ClientTrust.Anchors(ANCHOR.toReadBuffer())),
                ),
            ),
        )
    }
}

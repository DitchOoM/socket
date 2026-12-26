package com.ditchoom.quic.quiche

import com.ditchoom.quic.QuicOptions
import kotlin.test.Test
import kotlin.test.assertIs

/** On Android the system's trust is asked about a chain itself; roots of the caller's own stay BoringSSL's. */
class AndroidAsksTheSystemsTrustTests {
    @Test
    fun theDefaultOptionsAskTheSystem() {
        assertIs<SystemTrust.Judge>(systemTrust)
        assertIs<PlatformChainTrust.AfterHandshake>(platformChainTrust(QuicOptions.Default))
    }

    @Test
    fun rootsOfTheCallersOwnAreCheckedInTheHandshake() {
        assertIs<PlatformChainTrust.InHandshake>(platformChainTrust(QuicOptions.Default.withTrustedCaCertificatesPem(listOf("PEM"))))
    }
}

package com.ditchoom.quic.quiche

import com.ditchoom.address.Host
import com.ditchoom.address.IpAddress
import com.ditchoom.testkit.flight.recordedTest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.seconds

/**
 * What the SecTrust check (the iOS family's check of a QUIC server, after the handshake) matches a certificate on, by
 * the host the client connected to. The certificate under test is its own only anchor, so the verdict is the SSL
 * policy's name check alone: no keychain or trust store is touched, and nothing else can refuse it. Run on macOS
 * too, where the same evaluation is callable though the connect path leaves the check to BoringSSL.
 *
 * `ip-san` holds the two loopback addresses and no name, `dns-only` holds `localhost` and no address, `localhost` holds
 * both (`generateLocalhostCert`).
 */
class AppleSecTrustHostTests {
    private fun verdictOf(
        stem: String,
        host: Host,
        trusted: Boolean,
    ) = recordedTest(timeout = 90.seconds) {
        AppleTestCerts.skippingWhenSimulatorLacksFixtures(AppleSecTrustHostTests::class) {
            AppleSecTrustProbe.runningOnlyWhenSecTrustWorks(AppleSecTrustHostTests::class) {
                withContext(Dispatchers.Default) {
                    val chain = pemChainOf("$stem.crt")
                    val answer = withTimeout(60.seconds) { evaluateWithSecTrust(host.certificateHost, chain, anchors = chain) }
                    if (trusted) {
                        assertEquals(SystemTrustVerdict.Trusted, answer, "$stem certificate for host $host")
                    } else {
                        assertIs<SystemTrustVerdict.Untrusted>(answer, "$stem certificate for host $host")
                    }
                }
            }
        }
    }

    private fun trusted(
        stem: String,
        host: Host,
    ) = verdictOf(stem, host, trusted = true)

    private fun refused(
        stem: String,
        host: Host,
    ) = verdictOf(stem, host, trusted = false)

    @Test
    fun theNameLocalhostMatchesTheLocalhostCertificate() = trusted("localhost", Host("localhost"))

    @Test
    fun anIpv4AddressMatchesTheIpAddressOfTheCertificate() = trusted("ip-san", Host("127.0.0.1"))

    @Test
    fun anIpv6AddressMatchesTheIpAddressOfTheCertificate() = trusted("ip-san", Host("::1"))

    @Test
    fun aBracketedIpv6AddressHasItsBracketsStrippedAndMatches() = trusted("ip-san", Host("[::1]"))

    @Test
    fun anIpv6AddressWithAZoneHasItsZoneStrippedAndMatches() = trusted("ip-san", Host.Literal(IpAddress("::1%lo0")))

    @Test
    fun anIpv6AddressWithAZoneByIndexMatches() = trusted("ip-san", Host.Literal(IpAddress("::1%1")))

    @Test
    fun anAddressMatchesTheLocalhostCertificateThatHoldsIt() = trusted("localhost", Host("127.0.0.1"))

    @Test
    fun anIpv4AddressIsRefusedByACertificateWithOnlyTheDnsName() = refused("dns-only", Host("127.0.0.1"))

    @Test
    fun anIpv6AddressIsRefusedByACertificateWithOnlyTheDnsName() = refused("dns-only", Host("[::1]"))

    @Test
    fun aHostNameIsRefusedByACertificateWithOnlyTheIpAddresses() = refused("ip-san", Host("localhost"))
}

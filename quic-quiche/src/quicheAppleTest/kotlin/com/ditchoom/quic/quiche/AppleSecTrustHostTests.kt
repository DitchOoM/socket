@file:OptIn(ExperimentalEncodingApi::class)

package com.ditchoom.quic.quiche

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.deterministic
import com.ditchoom.quic.forEach
import com.ditchoom.testkit.flight.recordedTest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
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
    private fun certificate(stem: String): List<ReadBuffer> {
        val pem = AppleTestCerts.readText(AppleTestCerts.requireGenerated("$stem.crt"))
        return pem
            .split("-----BEGIN CERTIFICATE-----")
            .drop(1)
            .map { block ->
                val der = Base64.Mime.decode(block.substringBefore("-----END CERTIFICATE-----").filterNot { it.isWhitespace() })
                BufferFactory.deterministic().allocate(der.size.bytes).apply {
                    der.forEach { writeByte(it) }
                    resetForRead()
                }
            }
    }

    private fun verdictOf(
        stem: String,
        host: String,
        trusted: Boolean,
    ) = recordedTest(timeout = 90.seconds) {
        AppleTestCerts.skippingWhenSimulatorLacksFixtures(AppleSecTrustHostTests::class) {
            withContext(Dispatchers.Default) {
                val chain = certificate(stem)
                val answer = withTimeout(60.seconds) { evaluateWithSecTrust(host, chain, anchors = chain) }
                if (trusted) {
                    assertEquals(SystemTrustVerdict.Trusted, answer, "$stem certificate for host $host")
                } else {
                    assertIs<SystemTrustVerdict.Untrusted>(answer, "$stem certificate for host $host")
                }
            }
        }
    }

    private fun trusted(
        stem: String,
        host: String,
    ) = verdictOf(stem, host, trusted = true)

    private fun refused(
        stem: String,
        host: String,
    ) = verdictOf(stem, host, trusted = false)

    @Test
    fun theNameLocalhostMatchesTheLocalhostCertificate() = trusted("localhost", "localhost")

    @Test
    fun anIpv4AddressMatchesTheIpAddressOfTheCertificate() = trusted("ip-san", "127.0.0.1")

    @Test
    fun anIpv6AddressMatchesTheIpAddressOfTheCertificate() = trusted("ip-san", "::1")

    @Test
    fun aBracketedIpv6AddressHasItsBracketsStrippedAndMatches() = trusted("ip-san", "[::1]")

    @Test
    fun anIpv6AddressWithAZoneHasItsZoneStrippedAndMatches() = trusted("ip-san", "::1%lo0")

    @Test
    fun aBracketedIpv6AddressWithAZoneMatches() = trusted("ip-san", "[::1%lo0]")

    @Test
    fun anAddressMatchesTheLocalhostCertificateThatHoldsIt() = trusted("localhost", "127.0.0.1")

    @Test
    fun anIpv4AddressIsRefusedByACertificateWithOnlyTheDnsName() = refused("dns-only", "127.0.0.1")

    @Test
    fun anIpv6AddressIsRefusedByACertificateWithOnlyTheDnsName() = refused("dns-only", "[::1]")

    @Test
    fun aHostNameIsRefusedByACertificateWithOnlyTheIpAddresses() = refused("ip-san", "localhost")
}

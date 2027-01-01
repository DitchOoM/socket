@file:OptIn(ExperimentalIoApi::class, com.ditchoom.transport.tls.InsecureTlsApi::class)

package com.ditchoom.http.h3.webtransport

import com.ditchoom.buffer.toReadBuffer
import com.ditchoom.io.ExperimentalIoApi
import com.ditchoom.outcome.getOrElse
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.transport.tls.CertificateCheck
import com.ditchoom.transport.tls.CertificateHash
import com.ditchoom.transport.tls.ServerCertVerdict
import com.ditchoom.transport.tls.ServerCertVerifier
import com.ditchoom.transport.tls.TrustedRoots
import com.ditchoom.webtransport.WebTransportOptions
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.fail

class WebTransportPinsTests {
    private fun hash(of: String) = CertificateHash.sha256(of.repeat(32).toReadBuffer()).getOrElse { error("$it") }

    private val quic = QuicClientOptions.Default

    private fun sessionPinning(vararg of: String) = WebTransportOptions.Default.withServerCertificateHashes(of.map(::hash))

    private fun optionsOf(
        session: WebTransportOptions,
        check: CertificateCheck,
    ): QuicClientOptions = session.on(quic.withCertificateCheck(check))

    /** What a page in a browser gets: the hash alone, no authority. */
    @Test
    fun aSessionsHashesAloneDecideWhereTheConnectionHasNoCheckOfItsOwn() {
        val alone = quic.withCertificateCheck(CertificateCheck.ShortLivedCertificate.of(hash("a"), hash("b")))
        for (check in listOf(CertificateCheck.Required.Default, CertificateCheck.Skipped)) {
            val options = optionsOf(sessionPinning("a", "b"), check)
            assertEquals(alone.certificateCheck, options.certificateCheck)
            assertEquals(emptyList(), options.sessionHashes)
        }
    }

    /** A check that the app chose is never dropped or widened for a hash: both have to pass. */
    @Test
    fun aCheckOfTheAppsStaysWholeBesideASessionsHashes() {
        val verifier = ServerCertVerifier { ServerCertVerdict.Trusted }
        val own = CertificateCheck.Required.Default.withRoots(TrustedRoots.only(AUTHORITY.toReadBuffer()).getOrElse { fail("$it") })
        val chosen =
            listOf(
                own,
                CertificateCheck.Required.Default.withVerifiers(listOf(verifier)),
                CertificateCheck.VerifiersOnly.of(verifier),
                CertificateCheck.ShortLivedCertificate.of(hash("a"), hash("b")),
            )
        for (check in chosen) {
            val options = optionsOf(sessionPinning("b", "c"), check)
            assertEquals(check, options.certificateCheck)
            assertEquals(listOf(hash("b"), hash("c")), options.sessionHashes)
            assertEquals(emptyList(), optionsOf(WebTransportOptions.Default, check).sessionHashes)
        }
    }

    private companion object {
        val AUTHORITY =
            """
            -----BEGIN CERTIFICATE-----
            MIIBUjCB+KADAgECAhQYCG96Viegn7Ws/8YLspOQtJVYBjAKBggqhkjOPQQDAjAO
            MQwwCgYDVQQDDANvbmUwIBcNMjYxMjMxMTQyNDI1WhgPMjEyNjEyMDcxNDI0MjVa
            MA4xDDAKBgNVBAMMA29uZTBZMBMGByqGSM49AgEGCCqGSM49AwEHA0IABCNoc7JF
            vLfSnrWP0xCV57/kLHO6wM7seh0aCvVdyOQjO5UKEy1JB8/AIbu0XC63bcrlXlw5
            A1Y9l4dhd+UHUNGjMjAwMB0GA1UdDgQWBBSkjjeUQjuahKHePKFUkYabaxTzhDAP
            BgNVHRMBAf8EBTADAQH/MAoGCCqGSM49BAMCA0kAMEYCIQCHXbnnBBaaI8HImkGl
            Q4n1yi40sNvUmYcYKwD5OiJbDwIhAJRXOTSUnxTdmxLkCyG4I4IUEbkMtMLuHZ1z
            43AEG/Qo
            -----END CERTIFICATE-----
            """.trimIndent()
    }
}

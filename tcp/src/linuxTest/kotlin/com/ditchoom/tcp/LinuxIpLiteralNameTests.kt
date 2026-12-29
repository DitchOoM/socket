@file:OptIn(com.ditchoom.sansio.ExperimentalSansIoApi::class)

package com.ditchoom.tcp

import com.ditchoom.address.Dial
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.writeText
import com.ditchoom.io.write
import com.ditchoom.outcome.FailureKind
import com.ditchoom.transport.NetworkBinding
import com.ditchoom.transport.TransportFailure
import com.ditchoom.transport.assertFailsWithFailure
import com.ditchoom.transport.orThrow
import com.ditchoom.transport.readString
import com.ditchoom.transport.tls.CertificateCheck
import com.ditchoom.transport.tls.HostnameCheck
import com.ditchoom.transport.tls.TlsIdentity
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.seconds

/**
 * A certificate that names `localhost` and no IP: a trusting client that checks the name reaches it as `localhost` and is
 * refused for an IP literal (X509_V_ERR_IP_ADDRESS_MISMATCH), which no DNS SAN can stand in for.
 */
class LinuxIpLiteralNameTests {
    private val check = CertificateCheck.Required(HostnameCheck.Required)

    private suspend fun echoVia(
        trust: TestTrust,
        port: Int,
        host: String,
        tls: TlsConfig,
    ): String {
        val socket = EpollTcpClientConnection(anyNameIsLoopback(tls), NetworkBinding.DefaultRoute, trust.contexts)
        try {
            socket.open(Dial(host, port))
            socket.write { writeText("hi") }.orThrow()
            return socket.readString(deadline = 10.seconds)
        } finally {
            socket.close()
        }
    }

    @Test
    fun aCertificateWithoutTheIpIsRefusedForAnIpLiteralAndAcceptedForItsName() =
        runTestNoTimeSkipping(timeout = 60.seconds) {
            val identity =
                TlsIdentity.Pem(
                    BufferFactory.Default.wrap(DNS_ONLY_CERT_PEM.encodeToByteArray()),
                    BufferFactory.Default.wrap(DNS_ONLY_KEY_PEM.encodeToByteArray()),
                )
            withTlsServer(LinuxIpLiteralNameTests::class, TlsServerConfig.of(identity)) { port ->
                val trust = TestTrust()
                try {
                    trust.replaceCaFile(DNS_ONLY_CERT_PEM)
                    val tls = TlsConfig.Default.withCertificateCheck(check)
                    assertEquals("hi", echoVia(trust, port, "localhost", tls))
                    val refused = assertFailsWithFailure<TransportFailure.Tls> { echoVia(trust, port, "127.0.0.1", tls) }
                    assertEquals<FailureKind>(FailureKind.notSecure, refused.kind, "$refused")
                } finally {
                    trust.close()
                }
            }
        }
}

/** A self-signed P-256 certificate whose only SAN is DNS:localhost, valid until 2126, and its PKCS#8 key. */
private val DNS_ONLY_CERT_PEM: String =
    """
    -----BEGIN CERTIFICATE-----
    MIIBcDCCARagAwIBAgIUQBKyAVqaiIue7ccMPUXDN1RsdhQwCgYIKoZIzj0EAwIw
    EjEQMA4GA1UEAwwHZG5zb25seTAgFw0yNjEyMTMxODUxMDZaGA8yMTI2MTExOTE4
    NTEwNlowEjEQMA4GA1UEAwwHZG5zb25seTBZMBMGByqGSM49AgEGCCqGSM49AwEH
    A0IABJp9Qc1vCcZ9RfDOXKWsikLFkF6HU/MZYwjijC4rtK+IxdJjR/U43IRGiJbm
    BMp5E/JDhK5CqBvxbgbySd79plCjSDBGMB0GA1UdDgQWBBT0H9k9Ie9vSzaoRhAO
    THtNzHSsPDAUBgNVHREEDTALgglsb2NhbGhvc3QwDwYDVR0TAQH/BAUwAwEB/zAK
    BggqhkjOPQQDAgNIADBFAiA6CcDLZ44TbmsdcrOSE3ycX0hdRAr8n9/E0FiK8JEz
    zwIhAJ6zwDlejmuSbSvnGWiEDZXfZ1hJe7mchQc1QwoC9T4N
    -----END CERTIFICATE-----
    """.trimIndent()

private val DNS_ONLY_KEY_PEM: String =
    """
    -----BEGIN PRIVATE KEY-----
    MIGHAgEAMBMGByqGSM49AgEGCCqGSM49AwEHBG0wawIBAQQgXj4Ji28dJ7p1S4oQ
    u2r87cRtelUXLUo6KzeKKYeSIO+hRANCAASafUHNbwnGfUXwzlylrIpCxZBeh1Pz
    GWMI4owuK7SviMXSY0f1ONyERoiW5gTKeRPyQ4SuQqgb8W4G8kne/aZQ
    -----END PRIVATE KEY-----
    """.trimIndent()

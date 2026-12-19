package com.ditchoom.tcp

import com.ditchoom.address.Dial
import com.ditchoom.address.Dialed
import com.ditchoom.transport.TlsFault
import com.ditchoom.transport.TransportException
import com.ditchoom.transport.TransportFailure
import java.security.cert.CertificateException
import javax.net.ssl.SSLHandshakeException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/**
 * Unit tests for the JVM error-mapper's structured [ConnectionFailureReason] output (issue #166).
 * These call [wrapJvmException] with synthetic platform exceptions — no network — to pin the
 * cause-classification the mapper adds on top of the exception subtype.
 */
class JvmExceptionReasonTests {
    @Test
    fun outOfMemory_mapsToOutOfMemoryReason() {
        val mapped = wrapJvmException(OutOfMemoryError("Java heap space"))
        val other = assertIs<TransportFailure.Resource>(assertIs<TransportException>(mapped).failure)
        assertIs<TransportFailure.Connect.OutOfMemory>(other)
    }

    @Test
    fun sslHandshakeWithCertCause_mapsToTlsBadCertificate() {
        val ex = SSLHandshakeException("PKIX path building failed")
        ex.initCause(CertificateException("unable to find valid certification path"))
        val mapped = wrapJvmException(ex)
        val ssl = assertIs<TransportFailure.Tls>(assertIs<TransportException>(mapped).failure)
        assertEquals(FailureFacts.Cause.Trust, ssl.cause)
    }

    @Test
    fun sslHandshakeWithoutCert_mapsToTlsHandshake() {
        val mapped = wrapJvmException(SSLHandshakeException("Received fatal alert: handshake_failure"))
        val ssl = assertIs<TransportFailure.Tls>(assertIs<TransportException>(mapped).failure)
        // message says "handshake_failure" but no cert cause and no cert wording → generic handshake.
        assertIs<TlsFault.HandshakeFailed>(ssl)
    }

    @Test
    fun refused_carriesRefusedReason() {
        val mapped = wrapJvmException(java.net.ConnectException("Connection refused"), WhileDialing.To(Dialed.Target(Dial("h", 1))))
        val refused = assertIs<TransportFailure.Connect.Refused>(assertIs<TransportException>(mapped).failure)
        assertIs<TransportFailure.Connect.Refused>(refused)
    }
}

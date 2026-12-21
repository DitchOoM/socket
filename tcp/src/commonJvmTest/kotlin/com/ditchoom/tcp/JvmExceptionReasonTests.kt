package com.ditchoom.tcp

import com.ditchoom.address.Dial
import com.ditchoom.address.Dialed
import com.ditchoom.outcome.FailureFacts
import com.ditchoom.transport.SocketOperation
import com.ditchoom.transport.TlsFault
import com.ditchoom.transport.TransportFailure
import java.security.cert.CertificateException
import javax.net.ssl.SSLHandshakeException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/**
 * Unit tests for the JVM error-mapper's structured failure facts (issue #166).
 * These call [wrapJvmException] with synthetic platform exceptions — no network — to pin the
 * cause-classification the mapper adds on top of the exception subtype.
 */
class JvmExceptionReasonTests {
    @Test
    fun outOfMemory_mapsToOutOfMemoryReason() {
        val mapped = wrapJvmException(OutOfMemoryError("Java heap space"), WhileDialing.Not(SocketOperation.Read))
        assertIs<TransportFailure.Resource.OutOfMemory>(mapped.failure)
    }

    @Test
    fun sslHandshakeWithCertCause_mapsToTlsBadCertificate() {
        val ex = SSLHandshakeException("PKIX path building failed")
        ex.initCause(CertificateException("unable to find valid certification path"))
        val mapped = wrapJvmException(ex, WhileDialing.Not(SocketOperation.Read))
        val ssl = assertIs<TlsFault.CertificateInvalid>(mapped.failure)
        assertEquals(FailureFacts.Cause.Trust, ssl.cause)
    }

    @Test
    fun sslHandshakeWithoutCert_mapsToTlsHandshake() {
        val mapped =
            wrapJvmException(SSLHandshakeException("Received fatal alert: handshake_failure"), WhileDialing.Not(SocketOperation.Read))
        // message says "handshake_failure" but no cert cause and no cert wording → generic handshake.
        assertIs<TlsFault.HandshakeFailed>(mapped.failure)
    }

    @Test
    fun refused_carriesRefusedReason() {
        val mapped = wrapJvmException(java.net.ConnectException("Connection refused"), WhileDialing.To(Dialed.Target(Dial("h", 1))))
        assertIs<TransportFailure.Connect.Refused>(mapped.failure)
    }
}

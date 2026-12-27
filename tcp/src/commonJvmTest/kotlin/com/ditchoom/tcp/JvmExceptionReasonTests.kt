package com.ditchoom.tcp

import com.ditchoom.address.Dial
import com.ditchoom.address.Dialed
import com.ditchoom.outcome.FailureKind
import com.ditchoom.outcome.Retry
import com.ditchoom.outcome.retry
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
        assertEquals<FailureKind>(FailureKind.notSecure, ssl.kind)
    }

    @Test
    fun sslHandshakeWithoutCert_mapsToTlsHandshake() {
        val mapped =
            wrapJvmException(SSLHandshakeException("No appropriate protocol"), WhileDialing.Not(SocketOperation.Read))
        // No alert of the peer's, no cert cause and no cert wording → generic handshake.
        assertIs<TlsFault.HandshakeFailed>(mapped.failure)
    }

    /** The peer refused our certificate: its alert's own row, not a verdict of ours on the peer's certificate. */
    @Test
    fun sslHandshakeWithThePeersCertificateAlert_isThePeersRefusal() {
        val mapped =
            wrapJvmException(SSLHandshakeException("Received fatal alert: certificate_unknown"), WhileDialing.Not(SocketOperation.Read))
        assertEquals<Retry>(Retry.NotAsIs, assertIs<TlsFault.RefusedByPeer>(mapped.failure).kind.retry)
    }

    /** A chain our own check refused is our verdict, whatever alert the words around it name. */
    @Test
    fun aRefusedChainIsOurVerdictBeforeAnyAlertInTheWords() {
        val refused =
            SSLHandshakeException("Received fatal alert: internal_error").apply {
                initCause(java.security.cert.CertificateException("no root covers it"))
            }
        assertIs<TlsFault.CertificateInvalid>(wrapJvmException(refused, WhileDialing.Not(SocketOperation.Open)).failure)
    }

    /** Words are no verdict: a failure whose text only speaks of a certificate, with no refused chain behind it, judged nothing. */
    @Test
    fun wordsAboutACertificateAreNoVerdict() {
        val said = SSLHandshakeException("the server's certificate message could not be read")
        assertIs<TlsFault.HandshakeFailed>(wrapJvmException(said, WhileDialing.Not(SocketOperation.Open)).failure)
    }

    /** An alert no RFC lists stays the number it was; the JDK prints its byte signed (200 as -56). It promises nothing. */
    @Test
    fun anUnlistedAlertKeepsItsNumber() {
        val mapped =
            wrapJvmException(
                SSLHandshakeException("(unexpected_message) Unknown alert description (-56)"),
                WhileDialing.Not(SocketOperation.Read),
            )
        val fault = assertIs<TlsFault.RefusedByPeer>(mapped.failure)
        assertEquals(200, fault.alert.number)
        assertEquals<Retry>(Retry.Soon, fault.kind.retry)
    }

    @Test
    fun refused_carriesRefusedReason() {
        val mapped = wrapJvmException(java.net.ConnectException("Connection refused"), WhileDialing.To(Dialed.Target(Dial("h", 1))))
        assertIs<TransportFailure.Connect.Refused>(mapped.failure)
    }
}

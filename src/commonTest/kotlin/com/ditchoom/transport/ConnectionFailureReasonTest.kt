package com.ditchoom.transport

import com.ditchoom.address.Dial
import com.ditchoom.address.Dialed
import com.ditchoom.address.Host
import com.ditchoom.io.LocalStall
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/**
 * Cross-platform tests for the [ConnectionFailure] / [ConnectionFailureReason] surface (issue #166):
 * establishment/handshake exceptions expose an exhaustive, platform-neutral cause, recoverable off the
 * catch-all [TransportException] without knowing the concrete subtype.
 */
class ConnectionFailureReasonTest {
    @Test
    fun namedSubtypes_carryFixedReasons() {
        assertEquals(ConnectionFailureReason.Refused, TransportException(TransportFailure.Connect.Refused(DIALED)).reason)
        assertEquals(ConnectionFailureReason.NetworkUnreachable, TransportException(TransportFailure.Connect.NetworkUnreachable(DIALED)).reason)
        assertEquals(ConnectionFailureReason.HostUnreachable, TransportException(TransportFailure.Connect.HostUnreachable(DIALED)).reason)
        assertEquals(ConnectionFailureReason.UnknownHost, TransportException(TransportFailure.UnknownHost.NoAddress(Host("h") as Host.Name)).reason)
        assertEquals(
            ConnectionFailureReason.Timeout,
            TransportException(
                TransportFailure.Timeout.Platform(PlatformDetail.Text("x"), LocalStall.Unsupported),
            ).reason,
        )
    }

    @Test
    fun other_carriesArbitraryReason() {
        val e = TransportException(TransportFailure.Connect.OutOfMemory(DIALED))
        assertEquals(ConnectionFailureReason.OutOfMemory, e.reason)
    }

    @Test
    fun ssl_defaultsAndOverrides() {
        assertEquals(ConnectionFailureReason.TlsHandshake, TransportException(TlsFault.HandshakeFailed(PlatformDetail.Text("x"))).reason)
        assertEquals(
            ConnectionFailureReason.TlsBadCertificate,
            TransportException(TlsFault.CertificateInvalid(PlatformDetail.Text("x"))).reason,
        )
        assertEquals(ConnectionFailureReason.TlsProtocolMismatch, TransportException(TlsFault.Platform(PlatformDetail.Text("x"))).reason)
    }

    @Test
    fun reason_isRecoverableFromCatchAll() {
        val thrown: TransportException = TransportException(TransportFailure.Connect.Refused(DIALED))
        val reason = (thrown as? ConnectionFailure)?.reason
        assertIs<ConnectionFailureReason.Refused>(reason)
    }
}

private val DIALED = Dialed.Target(Dial("h", 443))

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
 * catch-all [SocketException] without knowing the concrete subtype.
 */
class ConnectionFailureReasonTest {
    @Test
    fun namedSubtypes_carryFixedReasons() {
        assertEquals(ConnectionFailureReason.Refused, SocketConnectionException.Refused(DIALED).reason)
        assertEquals(ConnectionFailureReason.NetworkUnreachable, SocketConnectionException.NetworkUnreachable(DIALED).reason)
        assertEquals(ConnectionFailureReason.HostUnreachable, SocketConnectionException.HostUnreachable(DIALED).reason)
        assertEquals(ConnectionFailureReason.UnknownHost, SocketUnknownHostException(Host("h") as Host.Name, Unresolved.NoAddress).reason)
        assertEquals(
            ConnectionFailureReason.Timeout,
            SocketTimeoutException(TimeoutContext.Platform(PlatformDetail.Text("x")), LocalStall.Unsupported).reason,
        )
    }

    @Test
    fun other_carriesArbitraryReason() {
        val e = SocketConnectionException.Other(ConnectionFailureReason.OutOfMemory, DIALED)
        assertEquals(ConnectionFailureReason.OutOfMemory, e.reason)
    }

    @Test
    fun ssl_defaultsAndOverrides() {
        assertEquals(ConnectionFailureReason.TlsHandshake, SSLHandshakeFailedException(TlsFault.Platform(PlatformDetail.Text("x"))).reason)
        assertEquals(
            ConnectionFailureReason.TlsBadCertificate,
            SSLHandshakeFailedException(
                TlsFault.Platform(PlatformDetail.Text("x")),
                reason = ConnectionFailureReason.TlsBadCertificate,
            ).reason,
        )
        assertEquals(ConnectionFailureReason.TlsProtocolMismatch, SSLProtocolException(TlsFault.Platform(PlatformDetail.Text("x"))).reason)
    }

    @Test
    fun reason_isRecoverableFromCatchAll() {
        val thrown: SocketException = SocketConnectionException.Refused(DIALED)
        val reason = (thrown as? ConnectionFailure)?.reason
        assertIs<ConnectionFailureReason.Refused>(reason)
    }
}

private val DIALED = Dialed.Target(Dial("h", 443))

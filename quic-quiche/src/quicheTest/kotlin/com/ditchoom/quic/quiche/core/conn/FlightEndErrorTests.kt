package com.ditchoom.quic.quiche.core.conn

import com.ditchoom.quic.QuicAppErrorCode
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.quiche.core.life.ConnEnd
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Which ends a limit on what a test keeps never drops the recording of: a close follows the error it carries, whichever
 * side sent it, and the ends nobody asked a verdict on are not failures.
 */
class FlightEndErrorTests {
    @Test
    fun aPeersTransportCloseFollowsItsError() {
        assertEquals(false, ConnEnd.ByPeerTransport(QuicError.NoError).inError(), "no error")
        assertEquals(true, ConnEnd.ByPeerTransport(QuicError.CryptoError(TLS_ALERT_BAD_CERTIFICATE)).inError(), "a TLS alert")
        assertEquals(true, ConnEnd.ByPeerTransport(QuicError.ProtocolViolation).inError(), "a transport error")
    }

    @Test
    fun aLocalCloseFollowsTheErrorItWasGiven() {
        assertEquals(false, ConnEnd.ByLocal(QuicError.NoError).inError(), "no error")
        assertEquals(true, ConnEnd.ByLocal(QuicError.CryptoError(TLS_ALERT_BAD_CERTIFICATE)).inError(), "a TLS alert")
        assertEquals(true, ConnEnd.ByLocal(QuicError.ProtocolViolation).inError(), "a transport error")
        assertEquals(true, ConnEnd.ByLocal(QuicError.ApplicationError(0x100L)).inError(), "an application code")
        assertEquals(true, ConnEnd.ByLocal(QuicError.ProcessingFailed).inError(), "a local failure")
    }

    @Test
    fun aPeersApplicationCloseFollowsItsCode() {
        assertEquals(false, ConnEnd.ByPeerApplication(QuicAppErrorCode(0L)).inError(), "code zero")
        assertEquals(true, ConnEnd.ByPeerApplication(QuicAppErrorCode(0x100L)).inError(), "a code")
    }

    @Test
    fun theEndsNobodyAskedAVerdictOnAreNotFailures() {
        listOf(ConnEnd.ServerClosed, ConnEnd.ServerClosedUnsettled, ConnEnd.LoopStopped, ConnEnd.NoErrorRecorded, ConnEnd.Released)
            .forEach { assertEquals(false, it.inError(), "$it") }
        listOf(ConnEnd.NetworkLost, ConnEnd.LocalAddressGone, ConnEnd.NoWayBack, ConnEnd.NoUsablePath)
            .forEach { assertEquals(true, it.inError(), "$it") }
    }

    private companion object {
        const val TLS_ALERT_BAD_CERTIFICATE = 42
    }
}

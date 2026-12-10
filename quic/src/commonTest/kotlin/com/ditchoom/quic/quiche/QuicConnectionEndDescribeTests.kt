package com.ditchoom.quic.quiche

import com.ditchoom.quic.QuicAppErrorCode
import com.ditchoom.quic.QuicCloseFrameType
import com.ditchoom.quic.QuicConnectionEnd
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.describe
import kotlin.test.Test
import kotlin.test.assertEquals

/** A connection's end, rendered for a log or a failure bundle, says who closed it, with what code, frame and reason. */
class QuicConnectionEndDescribeTests {
    @Test
    fun aPeerTransportCloseNamesItsCodeFrameAndReason() {
        val end =
            QuicConnectionEnd.ByASide.ByPeerTransport(
                QuicError.ProtocolViolation,
                QuicCloseFrameType.Named(0x06),
                "bad crypto",
            )
        assertEquals("peer: transport ProtocolViolation (0xa), frame CRYPTO (0x6), reason \"bad crypto\"", end.describe())
    }

    @Test
    fun aPeerTransportCloseWithoutFrameOrReasonSaysSo() {
        val end = QuicConnectionEnd.ByASide.ByPeerTransport(QuicError.FlowControlError)
        assertEquals("peer: transport FlowControlError (0x3), no frame named, no reason", end.describe())
    }

    @Test
    fun aPeerApplicationCloseNamesItsCodeAndReason() {
        val end = QuicConnectionEnd.ByASide.ByPeerApplication(QuicAppErrorCode(0x10c), "cancelled")
        assertEquals("peer: application 0x10c, reason \"cancelled\"", end.describe())
    }

    @Test
    fun anUnknownFrameTypeIsStillNamedInHex() {
        val end = QuicConnectionEnd.ByASide.ByPeerTransport(QuicError.ProtocolViolation, QuicCloseFrameType.Named(0x99))
        assertEquals("peer: transport ProtocolViolation (0xa), frame 0x99, no reason", end.describe())
    }

    @Test
    fun aReasonIsQuotedWithItsControlCharactersEscaped() {
        val end = QuicConnectionEnd.ByASide.ByPeerApplication(QuicAppErrorCode(1), "a\"b\nc")
        assertEquals("peer: application 0x1, reason \"a\\\"b\\nc\"", end.describe())
    }
}

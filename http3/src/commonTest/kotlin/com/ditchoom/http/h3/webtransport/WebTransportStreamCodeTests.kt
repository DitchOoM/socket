package com.ditchoom.http.h3.webtransport

import com.ditchoom.webtransport.WebTransportStreamCode
import com.ditchoom.webtransport.WebTransportAppErrorCode
import com.ditchoom.http.h3.Http3ErrorCode
import kotlin.test.Test
import kotlin.test.assertEquals

/** [WebTransportWire.decodeStreamCode] is total: every wire code lands in exactly one [WebTransportStreamCode]. */
class WebTransportStreamCodeTests {
    private fun application(n: UInt) = WebTransportStreamCode.Application(WebTransportAppErrorCode(n))

    @Test
    fun errorCodeConstants_matchTheDraft() {
        assertEquals(0x3994bd84L, WebTransportWire.WT_BUFFERED_STREAM_REJECTED)
        assertEquals(0x170d7b68L, WebTransportWire.WT_SESSION_GONE)
        assertEquals(0x045d4487L, WebTransportWire.WT_FLOW_CONTROL_ERROR)
        assertEquals(0x0817b3ddL, WebTransportWire.WT_ALPN_ERROR)
        assertEquals(0x212c0d48L, WebTransportWire.WT_REQUIREMENTS_NOT_MET)
        assertEquals(0x52e5ac983162L, WebTransportWire.WT_ERROR_LAST)
        assertEquals(WebTransportWire.WT_ERROR_LAST, WebTransportWire.toHttp3ErrorCode(0xFFFFFFFFL))
    }

    @Test
    fun namedCodes_decodeToTheirOwnVariants() {
        assertEquals(WebTransportStreamCode.SessionGone, WebTransportWire.decodeStreamCode(WebTransportWire.WT_SESSION_GONE))
        assertEquals(
            WebTransportStreamCode.BufferedStreamRejected,
            WebTransportWire.decodeStreamCode(WebTransportWire.WT_BUFFERED_STREAM_REJECTED),
        )
    }

    @Test
    fun theSliceEnds_andTheBoundaryCodeStraddlingASkip_roundTrip() {
        assertEquals(application(0u), WebTransportWire.decodeStreamCode(WebTransportWire.WT_ERROR_BASE))
        assertEquals(application(0xFFFFFFFFu), WebTransportWire.decodeStreamCode(WebTransportWire.WT_ERROR_LAST))
        assertEquals(application(0x1e7u), WebTransportWire.decodeStreamCode(WebTransportWire.toHttp3ErrorCode(0x1e7)))
    }

    @Test
    fun everyApplicationCodeInADenseWindowRoundTripsAndNoReservedSlotDecodesAsOne() {
        for (n in 0L..4000L) {
            assertEquals(application(n.toUInt()), WebTransportWire.decodeStreamCode(WebTransportWire.toHttp3ErrorCode(n)))
        }
        for (h in WebTransportWire.WT_ERROR_BASE..(WebTransportWire.WT_ERROR_BASE + 4000)) {
            val reserved = (h - 0x21) % 0x1f == 0L
            val decoded = WebTransportWire.decodeStreamCode(h)
            assertEquals(reserved, decoded is WebTransportStreamCode.Other, "0x${h.toString(16)}")
        }
    }

    @Test
    fun outsideTheSlice_isOtherWithTheWireCode() {
        val outside =
            listOf(
                0L,
                Http3ErrorCode.REQUEST_CANCELLED,
                Http3ErrorCode.NO_ERROR,
                WebTransportWire.WT_FLOW_CONTROL_ERROR,
                WebTransportWire.WT_ERROR_BASE - 1,
                WebTransportWire.WT_ERROR_LAST + 1,
                Long.MAX_VALUE,
            )
        for (wire in outside) assertEquals(WebTransportStreamCode.Other(wire), WebTransportWire.decodeStreamCode(wire))
    }
}

@file:OptIn(com.ditchoom.sansio.ExperimentalSansIoApi::class)

package com.ditchoom.http.h3

import com.ditchoom.outcome.End
import com.ditchoom.outcome.render
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** HTTP/3 reports a peer's break as every other protocol does: an [End.Violated] with a code, a spec reference and a path. */
class Http3ViolationEndTests {
    @Test
    fun aViolationIsAnEndViolatedCarryingItsWireCode() {
        val violated: End.Violated = Http3Violation.SecondSettingsFrame
        assertEquals(Http3ErrorCode.FRAME_UNEXPECTED, violated.code.wire)
        assertEquals("Http3/Violation/SecondSettingsFrame", violated.path)
        assertTrue(violated.render().startsWith("Failure/End/Broke/Violated/Http3/Violation/SecondSettingsFrame("))
    }

    @Test
    fun aLeafWithDataKeepsItsFieldsAndItsOwnCode() {
        val reset = Http3Violation.StreamResetByPeer(0x10c)
        assertEquals(0x10c, reset.resetCode)
        assertEquals(Http3ErrorCode.GENERAL_PROTOCOL_ERROR, reset.code.wire)
        assertEquals("Http3/Violation/StreamResetByPeer", reset.path)
    }
}

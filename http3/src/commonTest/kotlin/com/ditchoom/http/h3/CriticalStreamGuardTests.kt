package com.ditchoom.http.h3

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** RFC 9114 §6.2 and RFC 9204 §4.2: each critical stream once, whichever of two coroutines claims it first. */
class CriticalStreamGuardTests {
    @Test
    fun eachTypeIsClaimedOnce() {
        val guard = CriticalStreamGuard()
        for (type in CriticalStreamType.entries) assertNull(guard.claim(type))
        for (type in CriticalStreamType.entries) assertEquals(Http3Violation.DuplicateCriticalStream(type), guard.claim(type))
    }

    @Test
    fun aStreamClaimedWhileAnotherClaimsItIsADuplicate() {
        val guard = CriticalStreamGuard()
        var inner: Http3Violation? = Http3Violation.DuplicateCriticalStream(CriticalStreamType.CONTROL)
        var raced = false
        val outer =
            guard.claim(CriticalStreamType.CONTROL) {
                if (!raced) {
                    raced = true
                    inner = guard.claim(CriticalStreamType.CONTROL)
                }
            }
        assertNull(inner)
        assertEquals(Http3Violation.DuplicateCriticalStream(CriticalStreamType.CONTROL), outer)
    }

    @Test
    fun aClaimOfAnotherTypeMeanwhileIsNotLost() {
        val guard = CriticalStreamGuard()
        var raced = false
        val outer =
            guard.claim(CriticalStreamType.CONTROL) {
                if (!raced) {
                    raced = true
                    assertNull(guard.claim(CriticalStreamType.QPACK_ENCODER))
                }
            }
        assertNull(outer)
        val type = CriticalStreamType.QPACK_ENCODER
        assertEquals(Http3Violation.DuplicateCriticalStream(type), guard.claim(type))
    }

    @Test
    fun aClosedCriticalStreamIsItsOwnViolation() {
        val type = CriticalStreamType.QPACK_DECODER
        assertEquals(Http3Violation.ClosedCriticalStream(type), CriticalStreamGuard().peerClosed(type))
    }
}

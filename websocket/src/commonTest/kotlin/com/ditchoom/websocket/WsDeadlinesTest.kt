@file:OptIn(com.ditchoom.buffer.InternalBufferApi::class)

package com.ditchoom.websocket

import com.ditchoom.outcome.End
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours

/**
 * A wait the app sets as [Duration.INFINITE], or as something past the clock's range, must not become "time out now":
 * the deadline is the clock's reading plus the wait, and that sum must saturate instead of wrapping negative.
 */
class WsDeadlinesTest {
    private val unbounded = listOf(Duration.INFINITE, 100_000.days)

    /** A clock already well past zero, as any real one is. */
    private fun Rig.lateClock() = h.advance(1_000_000_000_000_000_000L)

    @Test
    fun anUnboundedHandshakeWaitDoesNotTimeOutAtOnce() {
        for (within in unbounded) {
            val rig = Rig(WsRequest("example.com", "/chat").withHandshakeWithin(within))
            rig.lateClock()
            rig.requestText()
            rig.h.advance(1.hours.inWholeNanoseconds)
            assertTrue(rig.above.ends.isEmpty(), "handshake within $within ended: ${rig.above.ends}")
        }
    }

    @Test
    fun anUnboundedProbeWaitDoesNotTimeOutAtOnce() {
        for (within in unbounded) {
            val rig = Rig(WsRequest("example.com", "/chat").withProbeWithin(within))
            rig.lateClock()
            rig.open()
            rig.h.probe()
            assertEquals(9, rig.frames().single().opcode)
            rig.h.advance(1.hours.inWholeNanoseconds)
            assertTrue(rig.above.ends.isEmpty(), "probe within $within ended: ${rig.above.ends}")
        }
    }

    @Test
    fun anUnboundedCloseWaitStillEndsWhenThePeerAnswers() {
        for (within in unbounded) {
            val rig = Rig(WsRequest("example.com", "/chat").withCloseWithin(within))
            rig.lateClock()
            rig.open()
            rig.above.finishOnFlush = true
            rig.h.flush()
            assertContentEquals(closePayload(1000), rig.frames().single().payload)
            rig.h.advance(1.hours.inWholeNanoseconds)
            assertTrue(rig.above.ends.isEmpty(), "close within $within ended: ${rig.above.ends}")
            rig.feed(serverFrame(8, closePayload(1000)))
            rig.h.finish()
            assertTrue(rig.above.ends.single() is End.WeClosed, "${rig.above.ends}")
        }
    }
}

package com.ditchoom.websocket

import com.ditchoom.outcome.End
import com.ditchoom.sansio.PeerPolicy
import com.ditchoom.sansio.Tolerable
import com.ditchoom.sansio.testkit.conformance.checkToleranceLedger
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * `WsViolation.InvalidUtf8` is the one rule an app may relax. Strict (the default) closes with 1007 (WsCarrierTest);
 * tolerated, the text check is skipped and the message goes through; everything else stays refused.
 *
 * What does not compile, because the constant's type is not [Tolerable]: `WsRequest("h", "/").tolerate(WsViolation.MaskedFrame)`
 * (proved by running the compiler: `MaskingIsNotTolerableTest`, JVM).
 */
class WsToleranceTest {
    private val lenient = WsRequest("example.com", "/chat").tolerate(WsViolation.InvalidUtf8)
    private val bad = byteArrayOf(0x68, 0xC3.toByte(), 0x28)

    @Test
    fun aToleratedTextMessageWithBadUtf8IsDelivered() {
        val rig = Rig(lenient).open()
        rig.feed(serverFrame(1, bad))
        assertEquals(1, rig.above.messages.size)
        assertTrue(rig.frames().isEmpty(), "no close frame: the link stays up")
    }

    @Test
    fun aToleratedFragmentedTextMessageWithBadUtf8IsDelivered() {
        val rig = Rig(lenient).open()
        rig.feed(serverFrame(1, byteArrayOf(0x68, 0xC3.toByte()), fin = false))
        rig.feed(serverFrame(0, byteArrayOf(0x28)))
        assertEquals(1, rig.above.messages.size)
    }

    @Test
    fun theDefaultIsStrict() {
        assertEquals(
            0,
            WsRequest("example.com", "/")
                .peer.tolerance.leaves.size,
        )
        val rig = Rig().open()
        rig.feed(serverFrame(1, bad))
        assertTrue(rig.above.messages.isEmpty())
        assertContentEquals(closePayload(1007), rig.frames().single().payload)
    }

    @Test
    fun aMaskedServerFrameIsStillAProtocolErrorUnderTolerance() {
        val rig = Rig(lenient).open()
        rig.feed(serverFrame(2, byteArrayOf(1, 2), mask = true))
        assertContentEquals(closePayload(1002), rig.frames().single().payload)
        rig.h.lose()
        val end = rig.above.ends.single()
        assertTrue(end is End.Violated, "$end")
        assertEquals<Any>(WsViolation.MaskedFrame, end)
    }

    @Test
    fun onlyInvalidUtf8IsRelaxable() {
        assertEquals(listOf<WsViolation>(WsViolation.InvalidUtf8), WsConformance.tolerable)
        val relaxable = WsConformance.leaves.filter { it is Tolerable<*> }
        assertEquals(1, relaxable.size)
        // Security rules are plain WsViolation constants: masking, framing, reserved bits.
        assertTrue(WsViolation.MaskedFrame !is Tolerable<*>)
        assertEquals(
            WsConformance.leaves.size,
            WsConformance.leaves
                .map { it.path }
                .toSet()
                .size,
        )
    }

    @Test
    fun theLedgerHoldsTheLenientRowAndAStrictDefault() {
        // The lenient rows are the two tests above: tolerated, a text message with bad UTF-8 is delivered.
        checkToleranceLedger(WsConformance, listOf(WsViolation.InvalidUtf8), PeerPolicy.strict<WsViolation>())
    }
}

@file:OptIn(ExperimentalDatagramApi::class)

package com.ditchoom.udp

import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.bytes
import com.ditchoom.transport.ExperimentalDatagramApi
import com.ditchoom.transport.datagram.Dscp
import com.ditchoom.transport.datagram.HopLimitPreference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/** The checked factories of the send-side requests and of [ShareLimits]: every refusal case, and both ends of every range. */
class MadeFactoryTests {
    @Test
    fun aDscpCodepointIsZeroToSixtyThree() {
        assertEquals(0, assertIs<Dscp.Code.Made.Ok>(Dscp.Code.of(0)).dscp.value)
        assertEquals(63, assertIs<Dscp.Code.Made.Ok>(Dscp.Code.of(63)).dscp.value)
        assertEquals(-1, assertIs<Dscp.Code.Made.OutOfRange>(Dscp.Code.of(-1)).given)
        assertEquals(64, assertIs<Dscp.Code.Made.OutOfRange>(Dscp.Code.of(64)).given)
    }

    @Test
    fun aHopLimitIsZeroToTwoHundredFiftyFive() {
        assertEquals(0, assertIs<HopLimitPreference.Hops.Made.Ok>(HopLimitPreference.Hops.of(0)).hops.value)
        assertEquals(255, assertIs<HopLimitPreference.Hops.Made.Ok>(HopLimitPreference.Hops.of(255)).hops.value)
        assertEquals(-1, assertIs<HopLimitPreference.Hops.Made.OutOfRange>(HopLimitPreference.Hops.of(-1)).given)
        assertEquals(256, assertIs<HopLimitPreference.Hops.Made.OutOfRange>(HopLimitPreference.Hops.of(256)).given)
    }

    @Test
    fun shareLimitsRefuseEachSizeThatHoldsNothing() {
        val ok = assertIs<ShareLimits.Made.Ok>(ShareLimits.of(1, 1, 1.bytes)).limits
        assertEquals(1, ok.inboxSlots)
        assertEquals(1, ok.outboxSlots)
        assertEquals(1.bytes, ok.slotBytes)
        assertEquals(0, assertIs<ShareLimits.Made.NoInboxSlots>(ShareLimits.of(0, 1, 1.bytes)).given)
        assertEquals(-3, assertIs<ShareLimits.Made.NoOutboxSlots>(ShareLimits.of(1, -3, 1.bytes)).given)
        assertEquals(ByteCount.ZERO, assertIs<ShareLimits.Made.SlotBytesOutOfRange>(ShareLimits.of(1, 1, ByteCount.ZERO)).given)
        val tooBig = (Int.MAX_VALUE.toLong() + 1).bytes
        assertEquals(tooBig, assertIs<ShareLimits.Made.SlotBytesOutOfRange>(ShareLimits.of(1, 1, tooBig)).given)
        assertIs<ShareLimits.Made.Ok>(ShareLimits.of(1, 1, Int.MAX_VALUE.toLong().bytes))
    }

    @Test
    fun theShareLimitsSettersCheckTheWholeAndKeepTheRest() {
        val changed = assertIs<ShareLimits.Made.Ok>(ShareLimits.Default.withInboxSlots(300)).limits
        assertEquals(300, changed.inboxSlots)
        assertEquals(ShareLimits.Default.outboxSlots, changed.outboxSlots)
        assertEquals(ShareLimits.Default.slotBytes, changed.slotBytes)
        assertIs<ShareLimits.Made.NoInboxSlots>(ShareLimits.Default.withInboxSlots(0))
        assertIs<ShareLimits.Made.NoOutboxSlots>(ShareLimits.Default.withOutboxSlots(0))
        assertIs<ShareLimits.Made.SlotBytesOutOfRange>(ShareLimits.Default.withSlotBytes(ByteCount.ZERO))
    }
}

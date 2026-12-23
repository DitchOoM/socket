@file:OptIn(InternalIoApi::class)

package com.ditchoom.udp

import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.DatagramRefusal
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame

/** What becomes of a qnet code. */
class QnetRefusalCodeTests {
    @Test
    fun anErrorWithNoCodeOfItsOwnKeepsTheSystemsNumber() {
        assertEquals(71, assertIs<DatagramRefusal.LinkRefusal.Broken.Os>(refusalOfQnet(Qn.OS + 71, 0)).errno)
        assertSame(DatagramRefusal.LinkRefusal.Broken.Unnamed, refusalOfQnet(NO_NUMBER, 0))
        assertSame(DatagramRefusal.Group.Unnamed, refusalOfGroup(NO_NUMBER, Qn.GROUP_JOIN))
        val pin = assertIs<DatagramRefusal.Pin.Refused>(refusalOfOpen(-(Qn.EPINREFUSED or ((Qn.OS + 71) shl Qn.CAUSE_SHIFT))))
        assertEquals(71, assertIs<DatagramRefusal.LinkRefusal.Broken.Os>(pin.cause).errno)
    }

    /** A pin is refused by a kind of its own where the system said one, whatever the code's word is elsewhere. */
    @Test
    fun aRefusedPinSaysWhetherTheNetworkIsGoneOrNotOurs() {
        fun pinned(cause: Int) = refusalOfOpen(-(Qn.EPINREFUSED or (cause shl Qn.CAUSE_SHIFT)))
        assertSame(DatagramRefusal.Pin.NetworkGone, pinned(Qn.ENETUNREACH))
        assertSame(DatagramRefusal.Pin.NetworkGone, pinned(Qn.EHOSTUNREACH))
        assertSame(DatagramRefusal.Pin.NotPermitted, pinned(Qn.EPERM))
        assertSame(DatagramRefusal.Pin.NotPermitted, pinned(Qn.EACCES))
        assertEquals(DatagramRefusal.Pin.Refused(DatagramRefusal.LinkRefusal.Broken.Invalid), pinned(Qn.EINVAL))
    }

    @Test
    fun aJoinWithNoAddressToJoinFromNamesTheInterfaceAndALeaveTheMembership() {
        assertSame(DatagramRefusal.Group.NoSuchInterface, refusalOfGroup(Qn.EADDRNOTAVAIL, Qn.GROUP_JOIN))
        assertSame(DatagramRefusal.Group.NotJoined, refusalOfGroup(Qn.EADDRNOTAVAIL, Qn.GROUP_LEAVE))
    }

    private companion object {
        /** `QN_OTHER`. */
        const val NO_NUMBER = 99
    }
}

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
        assertEquals(-1, assertIs<DatagramRefusal.LinkRefusal.Broken.Os>(refusalOfQnet(NO_NUMBER, 0)).errno)
        val pin = assertIs<DatagramRefusal.Pin.Refused>(refusalOfOpen(-(Qn.EPINREFUSED or ((Qn.OS + 71) shl Qn.CAUSE_SHIFT))))
        assertEquals(71, assertIs<DatagramRefusal.LinkRefusal.Broken.Os>(pin.cause).errno)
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

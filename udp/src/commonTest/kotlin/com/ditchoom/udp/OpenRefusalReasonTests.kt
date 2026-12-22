@file:OptIn(InternalIoApi::class)

package com.ditchoom.udp

import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.DatagramRefusal
import kotlin.test.Test
import kotlin.test.assertSame

/** What an open that failed says of its reason. */
class OpenRefusalReasonTests {
    @Test
    fun aBindTheSystemDoesNotPermitSaysSo() =
        assertSame(DatagramRefusal.Address.NotPermitted, DatagramRefusal.PeerRefusal.NotPermitted.forOpen())
}

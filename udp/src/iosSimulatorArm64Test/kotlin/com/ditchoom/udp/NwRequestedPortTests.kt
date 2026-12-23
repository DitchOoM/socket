package com.ditchoom.udp

import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * What the iOS simulator's system does (26.5, 27.1): a Network.framework UDP connection gets a port of the system's choice, whichever it
 * asked for. Red here means that the simulator keeps ports now, and NwConnectionReplacedPortTests can move to appleTest.
 */
class NwRequestedPortTests {
    @Test
    fun aConnectionInPlaceOfAnotherGetsAPortOfItsOwn() {
        val ports = aSocketGoesOn()
        assertTrue(ports.toSet().size > 1, "$ports")
    }
}

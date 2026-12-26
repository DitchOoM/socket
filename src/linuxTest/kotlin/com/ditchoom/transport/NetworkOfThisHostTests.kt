package com.ditchoom.transport

import kotlin.test.Test
import kotlin.test.assertIs

class NetworkOfThisHostTests {
    /** Every way of having no route is told from a refusal, so this holds with a network and without one. */
    @Test
    fun theHostSaysWhichNetworkItIsOn() {
        assertIs<AskedOn.DefaultNetwork>(networkOfThisHost())
    }
}

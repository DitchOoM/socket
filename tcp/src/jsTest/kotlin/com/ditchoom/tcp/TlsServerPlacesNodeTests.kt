package com.ditchoom.tcp

import kotlin.test.Test
import kotlin.time.Duration.Companion.seconds

/** The shared proof ([aClientIsServedWhileSilentOnesHoldEveryPlace]) on this platform's server. */
class TlsServerPlacesNodeTests {
    @Test
    fun aClientOfTheSameAddressIsServed() =
        runTestNoTimeSkipping(timeout = 60.seconds) { aClientIsServedWhileSilentOnesHoldEveryPlace("127.0.0.1", HandshakesSeen.ByTheOrder) }

    @Test
    fun aClientOfAnotherAddressIsServed() =
        runTestNoTimeSkipping(timeout = 60.seconds) { aClientIsServedWhileSilentOnesHoldEveryPlace("::1", HandshakesSeen.ByTheOrder) }
}

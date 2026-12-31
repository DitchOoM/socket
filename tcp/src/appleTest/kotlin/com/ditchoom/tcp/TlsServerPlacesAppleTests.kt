package com.ditchoom.tcp

import com.ditchoom.testkit.atDescriptorLimit
import kotlin.test.Test
import kotlin.time.Duration.Companion.seconds

/**
 * The shared proof ([aClientIsServedWhileSilentOnesHoldEveryPlace]) on this platform's server, for a client of another address: Network.framework does
 * not say which clients are silent, so one address's clients make no room for each other.
 */
class TlsServerPlacesAppleTests {
    @Test
    fun aClientOfAnotherAddressIsServed() =
        runTestNoTimeSkipping(timeout = 60.seconds) {
            atDescriptorLimit(
                DESCRIPTORS_OF_A_FULL_SERVER,
            ) { aClientIsServedWhileSilentOnesHoldEveryPlace("::1", HandshakesSeen.ByTheirLimits) }
        }
}

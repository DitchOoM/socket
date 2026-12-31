package com.ditchoom.tcp

import com.ditchoom.testkit.atDescriptorLimit
import kotlin.test.Test
import kotlin.time.Duration.Companion.seconds

/** The shared proof ([aClientIsServedWhileSilentOnesHoldEveryPlace]) on both of this platform's engines. */
abstract class TlsServerPlacesContract internal constructor(
    private val engine: LinuxEngine,
) {
    private fun aClientIsServed(host: String) =
        runTestNoTimeSkipping(timeout = 60.seconds) {
            atDescriptorLimit(DESCRIPTORS_OF_A_FULL_SERVER) {
                aClientIsServedWhileSilentOnesHoldEveryPlace(host, HandshakesSeen.ByTheirLimits) { engine.listener(it) }
            }
        }

    @Test
    fun aClientOfTheSameAddressIsServed() = aClientIsServed("127.0.0.1")

    @Test
    fun aClientOfAnotherAddressIsServed() = aClientIsServed("::1")
}

class EpollTlsServerPlacesTests : TlsServerPlacesContract(LinuxEngine.Epoll)

class RingTlsServerPlacesTests : TlsServerPlacesContract(LinuxEngine.Ring)

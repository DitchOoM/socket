package com.ditchoom.address

import com.ditchoom.testshared.AllocationWindows
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * What a datagram path does with an address it already holds allocates nothing: a [Port] (a value class), a held [IpAddress]
 * compared and hashed, a held [SocketAddress] read, compared and looked up. The smallest of several windows must be 0 B. Holds with
 * `-XX:TieredStopAtLevel=1` too.
 */
class AddressAllocationTest {
    private val v4: IpAddress = IpAddress("192.0.2.7")
    private val sameV4: IpAddress = IpAddress("192.0.2.7")
    private val v6: IpAddress = IpAddress("2001:db8::1")
    private val endpoint: SocketAddress = SocketAddress(v6, Port(4433))
    private val mapped: SocketAddress = SocketAddress(IpAddress("::ffff:192.0.2.7"), Port(4433))
    private val unmapped: SocketAddress = SocketAddress(v4, Port(4433))
    private val known: Set<SocketAddress> = setOf(unmapped, endpoint)
    private var sink = 0L

    private fun round() {
        for (i in 0 until ROUND_CALLS) {
            val port = Port(1 + i % 65000)
            sink += port.number
            if (v4 == sameV4) sink++
            sink += v6.hashCode()
            sink += endpoint.port.number + endpoint.ip.family.ordinal
            if (v4.unmapped() === v4) sink++
            if (endpoint == mapped) sink++
            if (mapped in known) sink++
        }
    }

    @Test
    fun holdingAndComparingAddressesAllocatesNothing() {
        repeat(WARM_UP) { round() }
        val smallest = AllocationWindows.smallestOf { round() }
        assertEquals(0L, smallest, "bytes in the smallest of ${AllocationWindows.WINDOWS} windows of $ROUND_CALLS calls")
    }

    private companion object {
        const val WARM_UP = 300
        const val ROUND_CALLS = 10_000
    }
}

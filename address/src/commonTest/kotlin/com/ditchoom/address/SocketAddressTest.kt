package com.ditchoom.address

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** [SocketAddress] compares the endpoint, never the class: a platform's own implementation and the one an app gets are one key. */
class SocketAddressTest {
    @OptIn(InternalAddressApi::class)
    private class OfAPlatform(
        override val ip: IpAddress,
        override val port: Port,
    ) : SocketAddress()

    private fun both(
        ip: String,
        port: Int = 443,
    ): List<SocketAddress> = listOf(SocketAddress(IpAddress(ip), Port(port)), OfAPlatform(IpAddress(ip), Port(port)))

    private fun assertOne(
        a: SocketAddress,
        b: SocketAddress,
    ) {
        assertTrue(a == b && b == a, "$a and $b are one endpoint")
        assertEquals(a.hashCode(), b.hashCode(), "one hash for $a and $b")
    }

    @Test
    fun twoImplementationsOfOneEndpointAreEqual() {
        for (ip in listOf("192.0.2.7", "2001:db8::1", "::1", "fe80::1", "fe80::1%2", "fe80::1%en0", "::ffff:192.0.2.7")) {
            for (a in both(ip)) for (b in both(ip)) assertOne(a, b)
        }
    }

    @Test
    fun anIpv4MappedAddressIsTheIpv4OneWhateverItsZone() {
        val mapped = IpAddress("::ffff:192.0.2.7") as IpAddress.V6
        val zoned = SocketAddress(IpAddress.V6(mapped.hi, mapped.lo, Zone.Index(InterfaceIndex(3))), Port(443))
        for (a in both("192.0.2.7") + zoned) for (b in both("::ffff:192.0.2.7") + zoned) assertOne(a, b)
        assertFalse(IpAddress("192.0.2.7") == mapped, "an address keeps the family it was given")
    }

    @Test
    fun anotherPortAddressOrZoneIsAnotherEndpoint() {
        val all =
            listOf(
                "192.0.2.7",
                "192.0.2.8",
                "::192.0.2.7",
                "2001:db8::1",
                "fe80::1",
                "fe80::1%2",
                "fe80::1%3",
                "fe80::1%en0",
                "fe80::1%en1",
            )
        for (a in all) {
            for (one in both(a)) {
                for (other in both(a, port = 444)) assertFalse(one == other, "$one and $other")
                for (b in all) if (a != b) for (other in both(b)) assertFalse(one == other, "$one and $other")
            }
        }
    }

    @Test
    fun itPrintsAsItIsWritten() {
        for (address in both("192.0.2.7")) assertEquals("192.0.2.7:443", address.toString())
        for (address in both("fe80::1%3")) assertEquals("[fe80::1%3]:443", address.toString())
    }
}

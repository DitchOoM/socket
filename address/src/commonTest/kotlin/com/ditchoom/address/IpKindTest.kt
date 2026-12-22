package com.ditchoom.address

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** What the registries' "Globally Reachable" column says of a block. */
private enum class Reachable { True, False, NotSaid }

/**
 * [IpAddress.kind] against the IANA special-purpose address registries, as downloaded on 2026-12-22
 * (iana-ipv4-special-registry-1.csv and iana-ipv6-special-registry-1.csv).
 */
class IpKindTest {
    /** One registry row: a block by its [first] and [last] address, what [reachable] says of it, and the kind we give it. */
    private class Row(
        val first: String,
        val last: String,
        val reachable: Reachable,
        val kind: IpKind,
    )

    private val v4Registry =
        listOf(
            Row("0.0.0.0", "0.255.255.255", Reachable.False, IpKind.Unspecified),
            Row("0.0.0.0", "0.0.0.0", Reachable.False, IpKind.Unspecified),
            Row("10.0.0.0", "10.255.255.255", Reachable.False, IpKind.Private),
            Row("100.64.0.0", "100.127.255.255", Reachable.False, IpKind.CarrierNat),
            Row("127.0.0.0", "127.255.255.255", Reachable.False, IpKind.Loopback),
            Row("169.254.0.0", "169.254.255.255", Reachable.False, IpKind.LinkLocal),
            Row("172.16.0.0", "172.31.255.255", Reachable.False, IpKind.Private),
            Row("192.0.0.0", "192.0.0.255", Reachable.False, IpKind.Reserved),
            Row("192.0.0.0", "192.0.0.7", Reachable.False, IpKind.Reserved),
            Row("192.0.0.8", "192.0.0.8", Reachable.False, IpKind.Reserved),
            Row("192.0.0.9", "192.0.0.9", Reachable.True, IpKind.Public),
            Row("192.0.0.10", "192.0.0.10", Reachable.True, IpKind.Public),
            Row("192.0.0.170", "192.0.0.171", Reachable.False, IpKind.Reserved),
            Row("192.0.2.0", "192.0.2.255", Reachable.False, IpKind.Documentation),
            Row("192.31.196.0", "192.31.196.255", Reachable.True, IpKind.Public),
            Row("192.52.193.0", "192.52.193.255", Reachable.True, IpKind.Public),
            Row("192.88.99.0", "192.88.99.255", Reachable.NotSaid, IpKind.Reserved),
            Row("192.88.99.2", "192.88.99.2", Reachable.False, IpKind.Reserved),
            Row("192.168.0.0", "192.168.255.255", Reachable.False, IpKind.Private),
            Row("192.175.48.0", "192.175.48.255", Reachable.True, IpKind.Public),
            Row("198.18.0.0", "198.19.255.255", Reachable.False, IpKind.Reserved),
            Row("198.51.100.0", "198.51.100.255", Reachable.False, IpKind.Documentation),
            Row("203.0.113.0", "203.0.113.255", Reachable.False, IpKind.Documentation),
            Row("240.0.0.0", "255.255.255.255", Reachable.False, IpKind.Reserved),
            Row("255.255.255.255", "255.255.255.255", Reachable.False, IpKind.Reserved),
        )

    private val v6Registry =
        listOf(
            Row("::1", "::1", Reachable.False, IpKind.Loopback),
            Row("::", "::", Reachable.False, IpKind.Unspecified),
            Row("64:ff9b:1::", "64:ff9b:1:ffff:ffff:ffff:ffff:ffff", Reachable.False, IpKind.Private),
            Row("100::", "100::ffff:ffff:ffff:ffff", Reachable.False, IpKind.Reserved),
            Row("100:0:0:1::", "100:0:0:1:ffff:ffff:ffff:ffff", Reachable.False, IpKind.Reserved),
            Row("2001::", "2001:1ff:ffff:ffff:ffff:ffff:ffff:ffff", Reachable.False, IpKind.Reserved),
            Row("2001::", "2001:0:ffff:ffff:ffff:ffff:ffff:ffff", Reachable.NotSaid, IpKind.Reserved),
            Row("2001:1::1", "2001:1::1", Reachable.True, IpKind.Public),
            Row("2001:1::2", "2001:1::2", Reachable.True, IpKind.Public),
            Row("2001:1::3", "2001:1::3", Reachable.True, IpKind.Public),
            Row("2001:2::", "2001:2:0:ffff:ffff:ffff:ffff:ffff", Reachable.False, IpKind.Reserved),
            Row("2001:3::", "2001:3:ffff:ffff:ffff:ffff:ffff:ffff", Reachable.True, IpKind.Public),
            Row("2001:4:112::", "2001:4:112:ffff:ffff:ffff:ffff:ffff", Reachable.True, IpKind.Public),
            Row("2001:10::", "2001:1f:ffff:ffff:ffff:ffff:ffff:ffff", Reachable.NotSaid, IpKind.Reserved),
            Row("2001:20::", "2001:2f:ffff:ffff:ffff:ffff:ffff:ffff", Reachable.True, IpKind.Public),
            Row("2001:30::", "2001:3f:ffff:ffff:ffff:ffff:ffff:ffff", Reachable.True, IpKind.Public),
            Row("2001:db8::", "2001:db8:ffff:ffff:ffff:ffff:ffff:ffff", Reachable.False, IpKind.Documentation),
            Row("2620:4f:8000::", "2620:4f:8000:ffff:ffff:ffff:ffff:ffff", Reachable.True, IpKind.Public),
            Row("3fff::", "3fff:fff:ffff:ffff:ffff:ffff:ffff:ffff", Reachable.False, IpKind.Documentation),
            Row("5f00::", "5f00:ffff:ffff:ffff:ffff:ffff:ffff:ffff", Reachable.False, IpKind.Reserved),
            Row("fc00::", "fdff:ffff:ffff:ffff:ffff:ffff:ffff:ffff", Reachable.False, IpKind.Private),
            Row("fe80::", "febf:ffff:ffff:ffff:ffff:ffff:ffff:ffff", Reachable.False, IpKind.LinkLocal),
        )

    // The three rows whose kind is the IPv4 address's inside (mapped, 64:ff9b::/96 and 2002::/16) are the test below.

    @Test
    fun everyRegistryRowHasItsKindAndOnlyAReachableOneIsPublic() {
        for (row in v4Registry + v6Registry) {
            assertEquals(row.kind, IpAddress(row.first).kind, row.first)
            assertEquals(row.kind, IpAddress(row.last).kind, row.last)
            assertEquals(row.reachable == Reachable.True, row.kind == IpKind.Public, "${row.first} to ${row.last}")
        }
    }

    @Test
    fun anIpv6AddressThatStandsForAnIpv4OneIsWhatThatOneIs() {
        for (row in v4Registry) {
            for (text in listOf(row.first, row.last)) {
                val low = v4Bits(text).toLong() and 0xffff_ffffL
                assertEquals(row.kind, IpAddress.V6(0L, 0xffff_0000_0000L or low).kind, "mapped $text")
                assertEquals(row.kind, IpAddress.V6(0x0064_ff9b_0000_0000L, low).kind, "NAT64 $text")
                assertEquals(row.kind, IpAddress.V6(0x2002_0000_0000_0000L or (low shl 16) or 0x7L, 0x1234L).kind, "6to4 $text")
            }
        }
        for (text in listOf("::ffff:8.8.8.8", "64:ff9b::808:808", "2002:808:808::1")) {
            assertEquals(IpAddress("8.8.8.8"), IpAddress(text).untranslated(), text)
        }
        assertEquals(IpAddress("2606:4700::1"), IpAddress("2606:4700::1").untranslated())
        assertEquals(IpKind.Public, IpAddress("::ffff:8.8.8.8").kind)
        assertEquals(IpKind.Public, IpAddress("64:ff9b::808:808").kind)
        assertEquals(IpKind.Public, IpAddress("2002:808:808::1").kind)
    }

    /** An interface zone is part of an address's equality and says nothing of where a global address goes: a list is compared without it. */
    @Test
    fun aZoneDoesNotHideAnAddressFromAList() {
        val denied = setOf(IpAddress("2606:4700:4700::1111"), IpAddress("8.8.8.8"))
        for (text in listOf("2606:4700:4700::1111%1", "2606:4700:4700::1111%en0", "::ffff:8.8.8.8%1", "64:ff9b::808:808%1")) {
            assertTrue(IpAddress(text).untranslated() in denied, text)
        }
    }

    /** Teredo (RFC 4380) carries its client's IPv4 address inverted, IPv4-compatible (RFC 4291) carries one as it is. */
    @Test
    fun thePublicIpv4AddressInTeredoOrAnIpv4CompatibleOneMakesNeitherPublic() {
        for (text in listOf("8.8.8.8", "10.0.0.1", "127.0.0.1", "169.254.169.254")) {
            val low = v4Bits(text).toLong() and 0xffff_ffffL
            val teredo = IpAddress.V6(0x2001_0000_0000_0000L or low, low.inv() and 0xffff_ffffL)
            assertEquals(IpKind.Reserved, teredo.kind, "Teredo $text")
            assertEquals(IpKind.Reserved, IpAddress.V6(0L, low).kind, "IPv4-compatible $text")
        }
    }

    /** The addresses on each side of a block, so an off-by-one prefix shows. */
    @Test
    fun theNeighboursOfABlockAreNotInIt() {
        for ((text, kind) in listOf(
            "1.0.0.0" to IpKind.Public,
            "9.255.255.255" to IpKind.Public,
            "11.0.0.0" to IpKind.Public,
            "100.63.255.255" to IpKind.Public,
            "100.128.0.0" to IpKind.Public,
            "126.255.255.255" to IpKind.Public,
            "128.0.0.0" to IpKind.Public,
            "169.253.255.255" to IpKind.Public,
            "169.255.0.0" to IpKind.Public,
            "172.15.255.255" to IpKind.Public,
            "172.32.0.0" to IpKind.Public,
            "191.255.255.255" to IpKind.Public,
            "192.0.1.0" to IpKind.Public,
            "192.0.3.0" to IpKind.Public,
            "192.88.98.255" to IpKind.Public,
            "192.88.100.0" to IpKind.Public,
            "192.167.255.255" to IpKind.Public,
            "192.169.0.0" to IpKind.Public,
            "198.17.255.255" to IpKind.Public,
            "198.20.0.0" to IpKind.Public,
            "198.51.99.255" to IpKind.Public,
            "198.51.101.0" to IpKind.Public,
            "203.0.112.255" to IpKind.Public,
            "203.0.114.0" to IpKind.Public,
            "223.255.255.255" to IpKind.Public,
            "224.0.0.0" to IpKind.Multicast,
            "239.255.255.255" to IpKind.Multicast,
            "::2" to IpKind.Reserved,
            "64:ff9b:0:0:0:1::" to IpKind.Reserved,
            "64:ff9b:2::" to IpKind.Reserved,
            "1fff:ffff::" to IpKind.Reserved,
            "2000::" to IpKind.Public,
            "2001:1::" to IpKind.Reserved,
            "2001:1::4" to IpKind.Reserved,
            "2001:4:111:ffff::" to IpKind.Reserved,
            "2001:4:113::" to IpKind.Reserved,
            "2001:40::" to IpKind.Reserved,
            "2001:200::" to IpKind.Public,
            "2001:db7:ffff::" to IpKind.Public,
            "2001:db9::" to IpKind.Public,
            "2001:ffff::" to IpKind.Public,
            "2003::" to IpKind.Public,
            "3ffe:ffff::" to IpKind.Public,
            "3fff:1000::" to IpKind.Public,
            "4000::" to IpKind.Reserved,
            "5f01::" to IpKind.Reserved,
            "fbff::" to IpKind.Reserved,
            "fe00::" to IpKind.Reserved,
            "fe7f:ffff::" to IpKind.Reserved,
            "fec0::" to IpKind.Private,
            "feff:ffff::" to IpKind.Private,
            "ff00::" to IpKind.Multicast,
            "ffff:ffff:ffff:ffff:ffff:ffff:ffff:ffff" to IpKind.Multicast,
        )) {
            assertEquals(kind, IpAddress(text).kind, text)
        }
    }

    @Test
    fun wellKnownAddresses() {
        for ((text, kind) in listOf(
            "8.8.8.8" to IpKind.Public,
            "2606:4700:4700::1111" to IpKind.Public,
            "169.254.169.254" to IpKind.LinkLocal,
            "fd00:ec2::254" to IpKind.Private,
            "100.100.100.200" to IpKind.CarrierNat,
            "::ffff:169.254.169.254" to IpKind.LinkLocal,
            "64:ff9b::a9fe:a9fe" to IpKind.LinkLocal,
            "2002:a9fe:a9fe::" to IpKind.LinkLocal,
            "fe80::1%3" to IpKind.LinkLocal,
        )) {
            assertEquals(kind, IpAddress(text).kind, text)
        }
    }

    private fun v4Bits(text: String): Int = (IpAddress(text) as IpAddress.V4).bits
}

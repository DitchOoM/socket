package com.ditchoom.address

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotEquals

class IpAddressTest {
    private fun ok(text: String): IpAddress = (IpAddress.parse(text) as IpParse.Parsed).address

    private fun problem(text: String): IpProblem = (IpAddress.parse(text) as IpParse.Invalid).problem

    @Test
    fun v4IsItsBitsInNetworkOrder() {
        assertEquals(0x7F000001, (ok("127.0.0.1") as IpAddress.V4).bits)
        assertEquals("255.0.10.200", ok("255.0.10.200").toString())
        assertEquals(IpAddress.LoopbackV4, ok("127.0.0.1"))
        assertEquals(IpFamily.V4, ok("1.2.3.4").family)
    }

    @Test
    fun v4Refusals() {
        assertEquals(IpProblem.Empty, problem(""))
        for (text in listOf(
            "1.2.3",
            "1.2.3.4.5",
            "256.1.1.1",
            "1..2.3",
            "1.2.3.",
            ".1.2.3",
            "a.b.c.d",
            "1.2.3.4x",
            "1234.1.1.1",
            "1.2.3.-4",
        )) {
            assertIs<IpProblem.BadIpv4>(problem(text), text)
        }
    }

    @Test
    fun everySpellingOfOneV6IsOneValue() {
        val loopback = ok("::1")
        assertEquals(loopback, ok("0:0:0:0:0:0:0:1"))
        assertEquals(loopback, ok("0000:0000:0000:0000:0000:0000:0000:0001"))
        assertEquals(loopback, ok("::0:1"))
        assertEquals(loopback.hashCode(), ok("0:0:0:0:0:0:0:1").hashCode())
        assertEquals(IpAddress.LoopbackV6, loopback)
        assertEquals(ok("2001:db8::ff00:42:8329"), ok("2001:0DB8:0:0:0:FF00:42:8329"))
        assertEquals(IpFamily.V6, loopback.family)
    }

    @Test
    fun v6PrintsAsRfc5952() {
        assertEquals("::1", ok("0:0:0:0:0:0:0:1").toString())
        assertEquals("::", ok("0:0:0:0:0:0:0:0").toString())
        assertEquals("2001:db8::1", ok("2001:0db8:0000:0000:0000:0000:0000:0001").toString())
        // the longest run wins; the first of equal runs; one lone zero group is not compressed
        assertEquals("2001:db8::1:0:0:1", ok("2001:db8:0:0:1:0:0:1").toString())
        assertEquals("2001:db8:0:1:1:1:1:1", ok("2001:db8:0:1:1:1:1:1").toString())
        assertEquals("1::", ok("1:0:0:0:0:0:0:0").toString())
        assertEquals("::ffff:192.0.2.7", ok("::ffff:c000:207").toString())
        for (text in listOf("::1", "fe80::1%3", "fe80::1%en0", "2001:db8::ff00:42:8329", "1:2:3:4:5:6:7:8", "::ffff:10.0.0.1")) {
            assertEquals(ok(text), ok(ok(text).toString()), text)
        }
    }

    @Test
    fun embeddedV4Tail() {
        assertEquals(ok("::ffff:c000:207"), ok("::ffff:192.0.2.7"))
        assertEquals(ok("64:ff9b::c000:221"), ok("64:ff9b::192.0.2.33"))
        assertIs<IpProblem.BadIpv6>(problem("1:2:3:4:5:6:7:1.2.3.4"))
        assertIs<IpProblem.BadIpv6>(problem("::1.2.3.4:5"))
        assertIs<IpProblem.BadIpv6>(problem("::1.2.3"))
    }

    @Test
    fun unmappedAndZone() {
        val mapped = ok("::ffff:192.0.2.7")
        assertIs<IpAddress.V6>(mapped)
        assertEquals(ok("192.0.2.7"), mapped.unmapped())
        assertEquals(ok("fe80::1"), ok("fe80::1").unmapped())
        assertEquals(ok("fe80::1"), ok("fe80::1%en0").withoutZone())
        assertNotEquals(ok("fe80::1%3"), ok("fe80::1%4"))
        assertNotEquals(ok("fe80::1%3"), ok("fe80::1"))
        assertEquals(Zone.Index(InterfaceIndex(3)), (ok("fe80::1%3") as IpAddress.V6).zone)
        assertEquals(Zone.Named(InterfaceName("en0")), (ok("fe80::1%en0") as IpAddress.V6).zone)
        assertEquals(Zone.None, (ok("fe80::1") as IpAddress.V6).zone)
    }

    @Test
    fun v6Refusals() {
        for (text in listOf(
            ":",
            ":1",
            "1:",
            "1::2::3",
            ":::",
            "1:2:3:4:5:6:7",
            "1:2:3:4:5:6:7:8:9",
            "12345::",
            "g::1",
            "::1::",
            "1:2:3:4:5:6:7:8::",
            "1::2:3:4:5:6:7:8",
        )) {
            assertIs<IpProblem.BadIpv6>(problem(text), text)
        }
        assertIs<IpProblem.BadZone>(problem("fe80::1%"))
        assertIs<IpProblem.BadZone>(problem("fe80::1%a b"))
        assertIs<IpProblem.BadZone>(problem("fe80::1%12345678901234567890"))
        assertEquals(8, (problem("fe80::1%") as IpProblem.BadZone).at)
    }

    @Test
    fun anAddressWrittenInCodeThatIsNoneThrowsItsTypedFault() {
        val fault = assertFailsWith<InvalidIpAddress> { IpAddress("1.2.3") }
        assertEquals("1.2.3", fault.text)
        assertIs<IpProblem.BadIpv4>(fault.problem)
        assertEquals(IpAddress.LoopbackV6, IpAddress("::1"))
    }

    @Test
    fun aNameIsNoAddress() {
        assertIs<IpProblem.BadIpv4>(problem("localhost"))
    }

    @Test
    fun socketAddressIsAnEndpointValue() {
        val a = SocketAddress(IpAddress("::1"), Port(443))
        assertEquals(a, SocketAddress(IpAddress("0:0:0:0:0:0:0:1"), Port(443)))
        assertNotEquals(a, SocketAddress(IpAddress("::1"), Port(444)))
        assertEquals("[::1]:443", a.toString())
        assertEquals("127.0.0.1:80", SocketAddress(IpAddress.LoopbackV4, Port(80)).toString())
    }
}

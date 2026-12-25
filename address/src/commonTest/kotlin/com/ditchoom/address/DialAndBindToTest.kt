package com.ditchoom.address

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs

class DialAndBindToTest {
    @Test
    fun dialShorthandBuildsAHostPort() {
        val dial = Dial("Example.COM", 443)
        assertEquals(Host("example.com"), dial.host)
        assertEquals(Port(443), dial.port)
        assertEquals(dial.host, dial.identity)
        assertEquals("example.com:443", dial.toString())
    }

    @Test
    fun dialRefusesWhatIsNoHostOrNoPort() {
        assertEquals(DialProblem.BadHost(HostProblem.Empty), assertFailsWith<InvalidDial> { Dial("", 443) }.problem)
        assertEquals(DialProblem.BadPort(PortProblem.Zero), assertFailsWith<InvalidDial> { Dial("a.test", 0) }.problem)
        assertEquals(DialProblem.BadPort(PortProblem.AboveMax), assertFailsWith<InvalidDial> { Dial("a.test", 70000) }.problem)
    }

    @Test
    fun loopbackDialsALiteralOfTheFamily() {
        assertEquals(Host.Literal(IpAddress.LoopbackV4), Dial.loopback(Port(80)).host)
        assertEquals(Host.Literal(IpAddress.LoopbackV6), Dial.loopback(Port(80), IpFamily.V6).host)
        assertEquals("[::1]:80", Dial.loopback(Port(80), IpFamily.V6).toString())
    }

    @Test
    fun parseReadsHostColonPort() {
        assertEquals(Dial("example.com", 443), assertIs<DialParse.Parsed>(Dial.parse("example.com:443")).dial)
        assertEquals(Dial.loopback(Port(8443), IpFamily.V6), assertIs<DialParse.Parsed>(Dial.parse("[::1]:8443")).dial)
        assertEquals(Dial("10.0.0.5", 22), assertIs<DialParse.Parsed>(Dial.parse("10.0.0.5:22")).dial)
    }

    @Test
    fun parseNamesEveryProblem() {
        fun problem(text: String) = assertIs<DialParse.Invalid>(Dial.parse(text)).problem
        assertEquals(DialProblem.NoPort, problem("example.com"))
        assertEquals(DialProblem.NoPort, problem("[::1]"))
        assertEquals(DialProblem.NoPort, problem("example.com:"), "a colon with no digits is no port (RFC 3986 3.2.3)")
        assertEquals(DialProblem.NoPort, problem("[::1]:"))
        assertEquals(DialProblem.UnbracketedIpv6, problem("::1:443"))
        assertEquals(DialProblem.BadPort(PortProblem.Zero), problem("a.test:0"))
        assertEquals(DialProblem.BadPort(PortProblem.AboveMax), problem("a.test:65536"))
        assertEquals(DialProblem.BadPort(PortProblem.NotDecimal), problem("a.test:http"))
        assertEquals(DialProblem.BadHost(HostProblem.Empty), problem(":443"))
    }

    @Test
    fun endpointsKeepTheirOrderAndIdentity() {
        val first = SocketAddress(IpAddress("2001:db8::1"), Port(4433))
        val second = SocketAddress(IpAddress("203.0.113.9"), Port(61002))
        val dial = Dial.Endpoints(first, listOf(second), identity = Host("peer.example"))
        assertEquals(listOf(first, second), dial.all)
        assertEquals(Host("peer.example"), dial.identity)
        assertEquals(dial, Dial.Endpoints(first, listOf(second), identity = Host("peer.example")))
    }

    @Test
    fun bindToNamesTheAddressAndThePort() {
        assertEquals(BindTo(BindAddress.AnyAddress(Stack.Dual), LocalPort.At(Port(7000))), BindTo.anyAddress(Port(7000)))
        assertEquals(BindTo(BindAddress.AnyAddress(Stack.Dual), LocalPort.Ephemeral), BindTo.Ephemeral)
        assertEquals(BindTo(BindAddress.Loopback(IpFamily.V6), LocalPort.Ephemeral), BindTo.loopback(LocalPort.Ephemeral, IpFamily.V6))
        assertEquals(BindTo(BindAddress.At(IpAddress("10.0.0.1")), LocalPort.At(Port(53))), BindTo.at(IpAddress("10.0.0.1"), Port(53)))
        assertEquals("*:7000", BindTo.anyAddress(Port(7000)).toString())
        assertEquals("[::1]:ephemeral", BindTo.loopback(LocalPort.Ephemeral, IpFamily.V6).toString())
    }

    @Test
    fun dialedRendersTheTargetOrTheEndpoint() {
        val dial = Dial("example.com", 443)
        val address = SocketAddress(IpAddress("2001:db8::1"), Port(443))
        assertEquals("example.com:443", Dialed.Target(dial).toString())
        assertEquals("[2001:db8::1]:443 for example.com", Dialed.Endpoint(address, dial).toString())
    }
}

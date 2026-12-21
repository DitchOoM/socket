package com.ditchoom.address

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs

class PortAndHostTest {
    private fun port(text: String): PortParse = Port.parse(text)

    @Test
    fun aPortIs1To65535() {
        assertEquals(443, Port(443).number)
        assertEquals(1, Port(1).number)
        assertEquals(65535, Port(65535).number)
        assertEquals(0, assertFailsWith<PortOutOfRange> { Port(0) }.number)
        assertEquals(70000, assertFailsWith<PortOutOfRange> { Port(70000) }.number)
        assertFailsWith<PortOutOfRange> { Port(-1) }
    }

    @Test
    fun portParseNeverThrows() {
        assertEquals(Port(8080), (port("8080") as PortParse.Parsed).port)
        assertEquals(Port(80), (port("0080") as PortParse.Parsed).port)
        assertEquals(PortProblem.Zero, (port("0") as PortParse.Invalid).problem)
        assertEquals(PortProblem.Zero, (port("000") as PortParse.Invalid).problem)
        assertEquals(PortProblem.AboveMax, (port("65536") as PortParse.Invalid).problem)
        assertEquals(PortProblem.AboveMax, (port("99999999999999999999") as PortParse.Invalid).problem)
        for (text in listOf("", "-1", "+1", "8 0", "0x50", "http", "１２")) {
            assertEquals(PortProblem.NotDecimal, (port(text) as PortParse.Invalid).problem, text)
        }
    }

    @Test
    fun aPortIsAnAtLocalPort() {
        val bind: LocalPort = LocalPort.At(Port(7000))
        val text =
            when (bind) {
                LocalPort.Ephemeral -> "any"
                is LocalPort.At -> "port ${bind.port.number}"
            }
        assertEquals("port 7000", text)
    }

    @Test
    fun backlog() {
        assertEquals((Backlog.AtMost.of(128) as Backlog.AtMost.Made.Ok).backlog, (Backlog.AtMost.of(128) as Backlog.AtMost.Made.Ok).backlog)
        assertEquals(0, assertIs<Backlog.AtMost.Made.BelowOne>(Backlog.AtMost.of(0)).given)
        assertEquals(-5, assertIs<Backlog.AtMost.Made.BelowOne>(Backlog.AtMost.of(-5)).given)
        assertEquals(1, assertIs<Backlog.AtMost.Made.Ok>(Backlog.AtMost.of(1)).backlog.connections)
    }

    private fun host(text: String): Host = (Host.parse(text) as HostParse.Parsed).host

    private fun problem(text: String): HostProblem = (Host.parse(text) as HostParse.Invalid).problem

    @Test
    fun aNameIsLowerCaseAsciiWithNoTrailingDot() {
        assertEquals("example.com", (host("Example.COM.") as Host.Name).ascii)
        assertEquals(host("example.com"), host("EXAMPLE.com"))
        assertEquals("my_service.internal", (host("my_service.internal") as Host.Name).ascii)
        assertEquals(Host.Localhost, host("localhost"))
        assertEquals(Host.Localhost.ascii, "localhost")
    }

    @Test
    fun aNonAsciiLabelIsItsALabel() {
        assertEquals("xn--bcher-kva.example", (host("bücher.example") as Host.Name).ascii)
        assertEquals("xn--bcher-kva.example", (host("BÜCHER。example") as Host.Name).ascii)
        assertEquals("xn--mnchen-3ya.de", (host("münchen.de") as Host.Name).ascii)
    }

    @Test
    fun bracketsAndLiteralsAreOneHost() {
        assertEquals(host("::1"), host("[::1]"))
        assertEquals(Host.Literal(IpAddress.LoopbackV6), host("::1"))
        assertEquals(Host.Literal(IpAddress.LoopbackV4), host("127.0.0.1"))
        assertIs<Host.Literal>(host("fe80::1%en0"))
        assertEquals(Sni.None, host("::1").sni)
        assertEquals(Sni.None, host("10.0.0.1").sni)
        assertEquals(Sni.Name(host("example.com") as Host.Name), host("example.com").sni)
    }

    @Test
    fun hostRefusals() {
        assertEquals(HostProblem.Empty, problem(""))
        assertEquals(HostProblem.Empty, problem("..."))
        assertEquals(HostProblem.EmptyLabel, problem("a..b"))
        assertEquals(HostProblem.EmptyLabel, problem(".a"))
        assertEquals(HostProblem.NumericLastLabel, problem("256.1.1.1"))
        assertEquals(HostProblem.NumericLastLabel, problem("1.2.3"))
        assertEquals(HostProblem.NumericLastLabel, problem("example.123"))
        assertIs<HostProblem.Forbidden>(problem("exa mple.com"))
        assertEquals(3, (problem("exa mple.com") as HostProblem.Forbidden).at)
        assertIs<HostProblem.Forbidden>(problem("a/b.com"))
        assertIs<HostProblem.BadIpv6>(problem("[1.2.3.4]"))
        assertIs<HostProblem.BadIpv6>(problem("[::1"))
        assertIs<HostProblem.BadIpv6>(problem("1::2::3"))
        assertIs<HostProblem.BadZone>(problem("fe80::1%"))
        assertEquals(HostProblem.LabelTooLong(0).label, (problem("a".repeat(64) + ".com") as HostProblem.LabelTooLong).label)
        assertEquals(HostProblem.NameTooLong, problem((1..64).joinToString(".") { "abc" }))
        assertEquals(63, ((host("a".repeat(63) + ".com") as Host.Name).ascii.substringBefore('.')).length)
    }

    @Test
    fun aHostWrittenInCodeThatIsNoneThrowsItsTypedFault() {
        val fault = assertFailsWith<InvalidHost> { Host("") }
        assertEquals("", fault.text)
        assertEquals(HostProblem.Empty, fault.problem)
        assertEquals(Host.Localhost, Host("LocalHost"))
    }
}

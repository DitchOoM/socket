package com.ditchoom.address

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/** The host rules every reading shares (HostForms.kt): one set of rows, read through Host.parse and through the octet function the heads use. */
@OptIn(InternalAddressApi::class)
class HostFormsTest {
    private fun problem(text: String): HostProblem = (Host.parse(text) as HostParse.Invalid).problem

    private fun host(text: String): Host = (Host.parse(text) as HostParse.Parsed).host

    /** Whether the octets of [text] are a host with no port, as a head's reader asks. */
    private fun octets(text: String): Boolean =
        readAuthority(text.length, ends = { false }) { text[it].code }.fold({ _, hostEnd, _ -> hostEnd == text.length }, { false })

    // A last label that is a number, in any form the URL Standard's "ends in a number" names, is an IPv4 address or the host is refused.
    @Test
    fun aNumberInTheLastLabelIsADottedDecimalAddressOrRefused() {
        for (text in listOf(
            "0x7f.0.0.0x1",
            "0x7f000001",
            "127.0.0.0x1",
            "0xc0.0xa8.0x0.0x1",
            "foo.0x4",
            "foo.0x",
            "foo.0X1F",
            "0x",
            "0x7f000001.",
            "foo.0x4.",
            "foo.0xfffffffffffffffffface123",
            "192.0x00a80001",
            "0.0xffffff",
            "127.1",
            "2130706433",
            "017700000001",
            "a.1",
            "256.1.1.1",
            "1.2.3.4.5",
            "0x7f.0.0.1.",
        )) {
            assertEquals(HostProblem.NumericLastLabel, problem(text), text)
            assertFalse(octets(text), text)
        }
        assertEquals(Host.Literal(IpAddress.LoopbackV4), host("127.0.0.1"))
        assertEquals(Host.Literal(IpAddress.LoopbackV4), host("127.0.0.1."))
        assertTrue(octets("127.0.0.1"))
    }

    @Test
    fun aLastLabelThatIsNoNumberIsAName() {
        for (text in listOf("0xz", "0x1g", "x1", "1a", "foo.0xg", "a-1", "1-a", "0.example", "123.example.com", "foo.bar1")) {
            assertIs<Host.Name>(host(text), text)
            assertTrue(octets(text), text)
        }
    }

    // RFC 3986 dec-octet has no leading zero: the text names one address to every reader.
    @Test
    fun anOctetHasNoLeadingZero() {
        for (text in listOf("010.0.0.1", "077.0.0.1", "1.2.3.08", "09.2.3.4", "00.0.0.1", "0.0.0.00", "1.2.3.04.")) {
            assertEquals(HostProblem.NumericLastLabel, problem(text), text)
        }
        for (text in listOf("[::ffff:010.0.0.1]", "::ffff:010.0.0.1", "[::1.2.3.08]", "[0:1:2:3:4:5:192.000.2.1]")) {
            assertIs<HostProblem.BadIpv6>(problem(text), text)
            assertFalse(octets(text), text)
        }
        assertEquals(Host.Literal(IpAddress.parse("10.0.0.1").let { (it as IpParse.Parsed).address }), host("10.0.0.1"))
        assertEquals(Host.Literal(IpAddress.parse("0.0.0.0").let { (it as IpParse.Parsed).address }), host("0.0.0.0"))
        assertIs<Host.Literal>(host("[::ffff:10.0.0.1]"))
        assertIs<IpParse.Invalid>(IpAddress.parse("010.0.0.1"))
        assertIs<IpParse.Invalid>(IpAddress.parse("::ffff:010.0.0.1"))
    }

    // No host text names a zone (RFC 6874 is not offered): the typed way is a Host.Literal of an address parsed with its zone.
    @Test
    fun noZoneIsInHostText() {
        for (text in listOf("[fe80::1%eth0]", "[fe80::1%25eth0]", "[1::%1]", "[::%31]", "fe80::1%eth0", "fe80::1%", "[fe80::1%]")) {
            assertIs<HostProblem.ZoneInText>(problem(text), text)
            assertFalse(octets(text), text)
        }
        assertEquals(7, (problem("[fe80::1%eth0]") as HostProblem.ZoneInText).at)
        val typed = Host.Literal((IpAddress.parse("fe80::1%eth0") as IpParse.Parsed).address)
        assertEquals("fe80::1%eth0", typed.toString())
        assertEquals("fe80::1", typed.certificateHost)
        assertEquals(Sni.None, typed.sni)
        assertEquals(Host.Literal(IpAddress.LoopbackV6), host("[::1]"))
    }

    // One trailing dot is the root of an absolute name (RFC 1034 section 3.1): the resolver is asked with it, and the certificate name, the
    // SNI and the Host field are the name without it. Two or more leave an empty label.
    @Test
    fun oneTrailingDotIsTheRootAndMoreAreRefused() {
        val absolute = host("Example.COM.") as Host.Name
        assertEquals("example.com.", absolute.lookup)
        assertEquals("example.com", absolute.ascii)
        assertEquals("example.com", absolute.certificateHost)
        assertEquals("example.com.", absolute.toString())
        assertEquals(Sni.Name(absolute), absolute.sni)
        assertNotEquals(host("example.com"), absolute)
        assertEquals("example.com", (host("example.com") as Host.Name).lookup)
        assertEquals(host("example.com\u3002"), absolute)
        assertEquals("example.com.", ((Dial("example.com.", 443)).identity as Host.Name).lookup)
        for (text in listOf("example.com..", "example.com...", "a..", "127.0.0.1..", "example\u3002\u3002", "example.com.\uFF0E")) {
            assertEquals(HostProblem.TrailingDots, problem(text), text)
        }
        assertEquals(HostProblem.Empty, problem("."))
        assertEquals(HostProblem.Empty, problem(".."))
        assertEquals(HostProblem.EmptyLabel, problem("a..b"))
        assertTrue(octets("example.com."))
        assertFalse(octets("."))
        assertFalse(octets("example.com.."))
    }

    // The same rules answer for an authority a dial names.
    @Test
    fun aDialReadsTheSameRules() {
        for (text in listOf("0x7f.0.0.1:80", "010.0.0.1:80", "[fe80::1%25eth0]:80", "example.com..:80")) {
            assertIs<DialParse.Invalid>(Dial.parse(text), text)
        }
        assertIs<DialParse.Parsed>(Dial.parse("example.com.:80"))
        assertIs<DialParse.Parsed>(Dial.parse("127.0.0.1:80"))
    }

    // A bracketed text is an IPv6 address or none, and the place it stopped is in the text.
    @Test
    fun aRefusedLiteralNamesAPlaceInTheText() {
        for (text in listOf("[1.2.3.4]", "[]", "[a]", "[::1.2.3.4.5]", "[1:2]", "[:]", "[12345::]", "[::1::]")) {
            val at = (problem(text) as? HostProblem.BadIpv6)?.at ?: 0
            assertTrue(at in 0..text.length - 2, "$text at $at")
            assertFalse(octets(text), text)
        }
        assertEquals(HostProblem.BadIpv6(0), problem("[1.2.3.4]"))
    }

    // Characters outside ASCII whose lower case is ASCII (U+212A, the Kelvin sign) are not a spelling of the ASCII name.
    @Test
    fun aLabelThatIsAsciiOnceInLowerCaseIsRefused() {
        assertEquals(HostProblem.Forbidden(0), problem("\u212A.example"))
        assertEquals(HostProblem.Forbidden(6), problem("www.sm\u212Aa.example"))
        assertEquals("xn--bcher-kva.example", host("bücher.example").toString())
    }

    @Test
    fun theLengthsOfANameAreCheckedWhereverItIsRead() {
        val label = "a".repeat(63)
        val longest = "$label.$label.$label.${"a".repeat(61)}"
        for (text in listOf(label, "$label.b", longest, "$longest.")) {
            assertIs<Host.Name>(host(text), text)
            assertTrue(octets(text), text)
        }
        assertEquals(HostProblem.LabelTooLong(0), problem("a$label.b"))
        assertEquals(HostProblem.LabelTooLong(1), problem("b.a$label"))
        assertEquals(HostProblem.NameTooLong, problem("${longest}a"))
        for (text in listOf("a$label.b", "b.a$label", "${longest}a", ".a", "a..b", ".")) assertFalse(octets(text), text)
    }

    // An authority is a host Host.parse reads and a port Port.parse reads, or none, for every text of these octets.
    @Test
    fun anAuthorityIsWhatTheHostAndPortParsersAccept() {
        val octets = "0x1a.:-[]%"
        var texts = listOf("")
        repeat(4) {
            texts = texts.flatMap { head -> octets.map { head + it } }
            for (text in texts) assertAgrees(text)
        }
        val pieces = listOf("", "1", "::", ":", "ffff:", "1:2:3:4:5:6:", "7:8", "1.2.3.4", "01.2.3.4", "12345", "g", "%1")
        for (a in pieces) {
            for (b in pieces) {
                for (c in pieces) {
                    assertAgrees("[$a$b$c]")
                    assertAgrees("[$a$b$c]:80")
                }
            }
        }
        for (port in listOf("", "0", "00", "080", "65535", "65536", "99999999", "4294967376", "-1", "8a")) {
            for (host in listOf("a", "1.2.3.4", "[::1]", "", "0x1", "a..b")) assertAgrees("$host:$port")
        }
    }

    private fun assertAgrees(text: String) {
        val bracket = if (text.startsWith('[')) text.indexOf(']') + 1 else 0
        val colon = text.indexOf(':', bracket)
        val hostText = if (colon < 0) text else text.substring(0, colon)
        val expected =
            when {
                Host.parse(hostText) is HostParse.Invalid -> "none"
                colon < 0 -> "$hostText"
                // RFC 3986 section 3.2.3: a colon with no digits is no port (Port.parse still refuses the empty text).
                colon == text.length - 1 -> "$hostText"
                else -> (Port.parse(text.substring(colon + 1)) as? PortParse.Parsed)?.let { "$hostText ${it.port}" } ?: "none"
            }
        val read =
            readAuthority(text.length, ends = { false }) { text[it].code }.fold(
                { end, hostEnd, port ->
                    assertEquals(text.length, end, text)
                    if (port == 0) text.substring(0, hostEnd) else "${text.substring(0, hostEnd)} $port"
                },
                { "none" },
            )
        // The same authority with something behind it that ends it.
        val longer = "$text/8:.x"
        val ended = readAuthority(longer.length, ends = { it == '/'.code }) { longer[it].code }.fold({ end, _, _ -> end }, { -1 })
        assertEquals(if (expected == "none") -1 else text.length, ended, text)
        if (expected != read) assertEquals(expected, read, text)
    }
}

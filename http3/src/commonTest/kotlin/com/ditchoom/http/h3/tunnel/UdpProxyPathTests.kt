package com.ditchoom.http.h3.tunnel

import com.ditchoom.address.Dial
import com.ditchoom.address.Host
import com.ditchoom.address.InterfaceIndex
import com.ditchoom.address.IpAddress
import com.ditchoom.address.Port
import com.ditchoom.address.Zone
import com.ditchoom.http.Authority
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** The URI template of a UDP proxy (RFC 9298 sections 2 and 3): what a client makes of it, what a proxy reads back, and what is no template. */
class UdpProxyPathTests {
    private val v4 = Dial("192.0.2.6", 443)

    /** RFC 9298, figure 1 and the example of section 3.4. */
    @Test
    fun theTemplatesOfTheRfcExpandAsItSays() {
        val v6 = Dial("2001:db8::42", 443)
        val rows =
            listOf(
                "/.well-known/masque/udp/{target_host}/{target_port}/" to "/.well-known/masque/udp/192.0.2.6/443/",
                "/masque?h={target_host}&p={target_port}" to "/masque?h=192.0.2.6&p=443",
                "/masque{?target_host,target_port}" to "/masque?target_host=192.0.2.6&target_port=443",
            )
        for ((template, path) in rows) assertEquals(path, UdpProxyPath(template).expand(v4))
        assertEquals("/.well-known/masque/udp/2001%3Adb8%3A%3A42/443/", UdpProxyPath.WellKnown.expand(v6))
        assertEquals(
            "/m?a=1&target_host=example.org&target_port=53",
            UdpProxyPath("/m?a=1{&target_host,target_port}").expand(Dial("example.org", 53)),
        )
        assertEquals("/m/example.org,53", UdpProxyPath("/m/{target_host,target_port}").expand(Dial("example.org", 53)))
    }

    @Test
    fun aVariableThatIsNotTheTargetsExpandsToNothing() {
        assertEquals("/m//192.0.2.6/443", UdpProxyPath("/m/{user}/{target_host}/{target_port}").expand(v4))
        assertEquals("/m?target_host=192.0.2.6&target_port=443", UdpProxyPath("/m{?user,target_host,target_port}").expand(v4))
    }

    @Test
    fun aProxyReadsBackEveryTargetItsClientsAskFor() {
        val targets = listOf(v4, Dial("2001:db8::42", 1), Dial("example.org", 65535), Dial("a-b_c.example.", 53))
        val templates =
            listOf(
                "/.well-known/masque/udp/{target_host}/{target_port}/",
                "/masque?h={target_host}&p={target_port}",
                "/masque{?target_host,target_port}",
                "/m?a=1{&target_port,target_host}",
                "/m/{target_host,target_port}",
                "/m/{user}/{target_host}/{target_port}",
            )
        for (text in templates) {
            for (target in targets) {
                val template = UdpProxyPath(text)
                val read = assertIs<PathRead.Target>(template.read(template.expand(target)), "$text for $target")
                assertEquals(target, read.target, text)
            }
        }
    }

    @Test
    fun aPathCutAnywhereIsNoTarget() {
        val path = UdpProxyPath.WellKnown.expand(Dial("2001:db8::42", 443))
        for (cut in 0 until path.length) {
            assertTrue(UdpProxyPath.WellKnown.read(path.substring(0, cut)) !is PathRead.Target, "cut at $cut")
        }
    }

    @Test
    fun whatStandsInThePathMustBeAHostAndAPort() {
        val bad =
            listOf(
                // empty, a port of none, zero and over, brackets, a zone, a broken escape, an octet that is not ASCII, a control character, a slash.
                "/443/",
                "192.0.2.6//",
                "192.0.2.6/0/",
                "192.0.2.6/65536/",
                "192.0.2.6/4x/",
                "%5B2001%3Adb8%3A%3A42%5D/443/",
                "fe80%3A%3A1%25eth0/443/",
                "a%2/443/",
                "a%zz/443/",
                "caf%C3%A9.example/443/",
                "a%00b/443/",
                "a%2Fb/443/",
                "256.1.1.1/443/",
                "0x7f.1/443/",
                "127.1/443/",
                "0177.0.0.1/443/",
                "2130706433/443/",
            )
        for (rest in bad) assertEquals(PathRead.BadTarget, UdpProxyPath.WellKnown.read("/.well-known/masque/udp/$rest"), rest)
        for (other in listOf("/", "", "/.well-known/masque/tcp/a/1/", "/.well-known/masque/udp/a/1/more")) {
            assertEquals(PathRead.NotThisPath, UdpProxyPath.WellKnown.read(other), other)
        }
    }

    @Test
    fun aTextThatIsNoTemplateSaysWhy() {
        fun problem(path: String) = assertIs<UdpProxyPathParse.Invalid>(UdpProxyPath.parse(path), path).problem
        assertEquals(UdpProxyTemplateProblem.NoPath, problem("masque/{target_host}/{target_port}"))
        assertEquals(UdpProxyTemplateProblem.VariableNotOnce("target_port"), problem("/{target_host}/"))
        assertEquals(UdpProxyTemplateProblem.VariableNotOnce("target_host"), problem("/{target_port}/"))
        assertEquals(UdpProxyTemplateProblem.VariableNotOnce("target_host"), problem("/{target_host}/{target_host}/{target_port}/"))
        for (operator in listOf("+", "#", ".", "/", ";", "=", ",", "!", "@", "|")) {
            assertEquals(UdpProxyTemplateProblem.OperatorNotAllowed(1), problem("/{${operator}target_host}/{target_port}"), operator)
        }
        assertEquals(UdpProxyTemplateProblem.OperatorNotAllowed(1), problem("/{target_host*}/{target_port}"))
        assertEquals(UdpProxyTemplateProblem.OperatorNotAllowed(1), problem("/{target_host:3}/{target_port}"))
        assertEquals(UdpProxyTemplateProblem.BadExpression(1), problem("/{target_host"))
        assertEquals(UdpProxyTemplateProblem.BadExpression(1), problem("/{}"))
        assertEquals(UdpProxyTemplateProblem.BadExpression(1), problem("/{target_host,}/{target_port}"))
        assertEquals(UdpProxyTemplateProblem.BadExpression(1), problem("/{target host}/{target_port}"))
        for (c in listOf(" ", "\u00e9", "\n", "}", "\"", "#", "%", "%g0")) {
            assertEquals(UdpProxyTemplateProblem.Forbidden(2), problem("/a$c{target_host}/{target_port}"), c)
        }
    }

    @Test
    fun aWholeTemplateHasTheProxyInIt() {
        val template = UdpProxyTemplate("https://proxy.example.org:4443/masque{?target_host,target_port}")
        assertEquals(Authority("proxy.example.org:4443"), template.authority)
        assertEquals("https://proxy.example.org:4443/masque{?target_host,target_port}", template.toString())
        assertEquals(
            UdpProxyTemplate("https://p.example/.well-known/masque/udp/{target_host}/{target_port}/"),
            UdpProxyTemplate.wellKnown(Authority("p.example")),
        )

        fun problem(text: String) = assertIs<UdpProxyTemplateParse.Invalid>(UdpProxyTemplate.parse(text), text).problem
        assertEquals(UdpProxyTemplateProblem.NotHttps, problem("http://p.example/{target_host}/{target_port}"))
        assertEquals(UdpProxyTemplateProblem.NoPath, problem("https://p.example"))
        assertEquals(UdpProxyTemplateProblem.BadAuthority, problem("https:///{target_host}/{target_port}"))
        assertEquals(UdpProxyTemplateProblem.BadAuthority, problem("https://{target_host}/{target_port}"))
        assertEquals(UdpProxyTemplateProblem.Forbidden(18), problem("https://p.example/ {target_host}/{target_port}"))
        assertFailsWith<InvalidUdpProxyTemplate> { UdpProxyTemplate("proxy") }
    }

    @Test
    fun aZoneIsSeenInATarget() {
        val zoned = Host.Literal(IpAddress.V6(0xfe80L shl 48, 1L, Zone.Index(InterfaceIndex(3L))))
        assertTrue(Dial(zoned, Port(1)).host.hasZone())
        assertTrue(!v4.host.hasZone())
        assertTrue(!Dial("example.org", 1).host.hasZone())
    }
}

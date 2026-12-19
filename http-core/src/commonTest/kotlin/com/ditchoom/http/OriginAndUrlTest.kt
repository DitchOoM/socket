package com.ditchoom.http

import com.ditchoom.address.Dial
import com.ditchoom.address.Host
import com.ditchoom.address.HostProblem
import com.ditchoom.address.Port
import com.ditchoom.address.PortProblem
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs

class OriginAndUrlTest {
    @Test
    fun anOriginGivesItsDialAndItsAuthority() {
        val origin = Origin.Https("example.com")
        assertEquals(Dial("example.com", 443), origin.dial)
        assertEquals("example.com", origin.authority.text)
        assertEquals("example.com:8443", Origin.Https("example.com", 8443).authority.text)
        assertEquals("[::1]:8080", Origin.Http(Host("::1"), Port(8080)).authority.text)
        assertEquals("[::1]", Origin.Https(Host("[::1]")).authority.text)
        assertEquals("example.com:443", Origin.Http("example.com", 443).authority.text)
    }

    @Test
    fun originParsesTheSchemeHostAndPort() {
        assertEquals(Origin.Https("example.com"), Origin("https://Example.com"))
        assertEquals(Origin.Http("example.com", 8080), Origin("http://example.com:8080/"))
        assertEquals(OriginParse.Invalid("https://a.test/x", UrlProblem.NotAnOrigin), Origin.parse("https://a.test/x"))
    }

    @Test
    fun urlKeepsThePathAndQueryAndDropsTheFragment() {
        val url = Url.Https("https://example.com:4433/wt?x=1#frag")
        assertEquals(Origin.Https("example.com", 4433), url.origin)
        assertEquals("/wt?x=1", url.target.text)
        assertEquals("/", Url.Https("https://example.com").target.text)
        assertEquals("/?a=b", Url.Https("https://example.com?a=b").target.text)
    }

    @Test
    fun urlBySchemeRefusesTheOtherScheme() {
        assertEquals(
            UrlProblem.UnsupportedScheme(Scheme.Http),
            assertFailsWith<InvalidUrl> { Url.Https("http://localhost:4433/wt") }.problem,
        )
        assertIs<Url.Http>(Url("http://localhost/x"))
    }

    @Test
    fun urlNamesEveryProblem() {
        fun problem(text: String) = assertIs<UrlParse.Invalid>(Url.parse(text)).problem
        assertEquals(UrlProblem.NoScheme, problem("example.com/x"))
        assertEquals(UrlProblem.UnsupportedScheme(Scheme("ftp")), problem("ftp://example.com/"))
        assertEquals(UrlProblem.NoAuthority, problem("https:///x"))
        assertEquals(UrlProblem.UserInfo, problem("https://user:pw@example.com/"))
        assertEquals(UrlProblem.BadPort(PortProblem.AboveMax), problem("https://example.com:70000/"))
        assertEquals(UrlProblem.BadPort(PortProblem.Zero), problem("https://example.com:0/"))
        assertEquals(UrlProblem.BadHost(HostProblem.EmptyLabel), problem("https://a..b/"))
    }

    @Test
    fun anIpv6UrlKeepsItsBracketsOffTheHost() {
        val url = Url.Https("https://[::1]:443/")
        assertEquals(Host("::1"), url.origin.host)
        assertEquals("[::1]", url.origin.authority.text)
    }
}

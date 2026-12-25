package com.ditchoom.http

import com.ditchoom.address.Dial
import com.ditchoom.address.Host
import com.ditchoom.address.HostProblem
import com.ditchoom.address.Port
import com.ditchoom.address.PortProblem
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals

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
        assertEquals(OriginParse.Invalid(UrlProblem.NotAnOrigin), Origin.parse("https://a.test/x"))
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
        assertEquals(UrlProblem.BadPort(PortProblem.AboveMax, 20), problem("https://example.com:70000/"))
        assertEquals(UrlProblem.BadPort(PortProblem.Zero, 20), problem("https://example.com:0/"))
        assertEquals(UrlProblem.BadHost(HostProblem.EmptyLabel, 8), problem("https://a..b/"))
        assertEquals(UrlProblem.BadHost(HostProblem.Forbidden(5), 7), problem("http://[::1]x/"))
        assertEquals(UrlProblem.BadTarget(13), problem("https://a.b/x y"))
        assertEquals(UrlProblem.BadTarget(13), problem("https://a.b?x y"))
        assertEquals(UrlProblem.BadTarget(12), problem("https://a.b/%zz"))
    }

    @Test
    fun whatRefusesATextNeverShowsIt() {
        val secret = "https://a.b/x y?token=s3cret"
        val shown =
            listOf(
                Url.parse(secret).toString(),
                Origin.parse("https://a.b/x?token=s3cret").toString(),
                assertFailsWith<InvalidUrl> { Url(secret) }.let { "$it ${it.message}" },
                BadUrl(assertIs<UrlParse.Invalid>(Url.parse(secret)).problem).toString(),
            )
        for (text in shown) assertFalse("s3cret" in text, text)
    }

    @Test
    fun anIpv6UrlKeepsItsBracketsOffTheHost() {
        val url = Url.Https("https://[::1]:443/")
        assertEquals(Host("::1"), url.origin.host)
        assertEquals("[::1]", url.origin.authority.text)
    }

    // The host rules are one set (:address) for a URL, an origin, a Location, a Host field value and an :authority.
    @Test
    fun theHostRulesAreOneSetWhereverAHostIsRead() {
        val refused =
            listOf(
                "0x7f.0.0.1",
                "0x7f000001",
                "127.0.0.0x1",
                "foo.0x",
                "127.1",
                "010.0.0.1",
                "1.2.3.08",
                "[::ffff:010.0.0.1]",
                "[fe80::1%25eth0]",
                "[fe80::1%eth0]",
                "example.com..",
            )
        val base = (Url.parse("http://a.test/x") as UrlParse.Parsed).url
        for (host in refused) {
            assertIs<UrlParse.Invalid>(Url.parse("http://$host/"), host)
            assertIs<OriginParse.Invalid>(Origin.parse("https://$host"), host)
            assertIs<Resolved.Refused>(resolveLocation(base, Fragment.None, "http://$host/next"), host)
            assertIs<Resolved.Refused>(resolveLocation(base, Fragment.None, "//$host/next"), host)
            assertFailsWith<InvalidSyntax>("Authority $host") { Authority(host) }
            assertFailsWith<InvalidSyntax>("Authority $host:80") { Authority("$host:80") }
        }
        for (host in listOf("example.com", "example.com.", "127.0.0.1", "127.0.0.1.", "[::1]", "[::ffff:10.0.0.1]", "a_b.test")) {
            assertIs<UrlParse.Parsed>(Url.parse("http://$host/"), host)
            assertEquals(host, Authority(host).text)
        }
        // One trailing dot is the root of an absolute name: the origin holds the name without it.
        assertEquals(
            "example.com",
            (Url.parse("https://example.com./") as UrlParse.Parsed)
                .url.origin.authority.text,
        )
    }

    // An absolute name is another origin, so it shares no connection with the relative one; the Host field is the name without the dot.
    @Test
    fun anAbsoluteNameIsAnotherOriginWithTheSameHostField() {
        val absolute = Origin.Https("example.com.")
        assertNotEquals<Origin>(Origin.Https("example.com"), absolute)
        assertEquals("example.com", absolute.authority.text)
        assertEquals("example.com.", (absolute.dial.host as Host.Name).lookup)
        assertEquals(absolute, Origin("https://example.com./"))
    }
}

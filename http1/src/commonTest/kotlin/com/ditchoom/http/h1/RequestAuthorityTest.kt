package com.ditchoom.http.h1

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.http.HeadLimits
import com.ditchoom.http.InvalidSyntax
import com.ditchoom.http.Method
import com.ditchoom.http.h1.testkit.requestHead
import com.ditchoom.http.textOr
import com.ditchoom.sansio.FieldName
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** The one authority a request is for: its target's when it names one, whatever Host says (RFC 9112 section 3.2.2), else Host. */
class RequestAuthorityTest {
    private fun authority(
        line: String,
        vararg fields: String,
    ): String =
        RequestParser(HeadLimits.Default).parse(
            offer(bytes("$line\r\n" + fields.joinToString("") { "$it\r\n" } + "\r\n")),
            { "MORE" },
            { "${it.authority} ${it.fields.textOr(FieldName("host"), "-")}" },
            { it.toString() },
        )

    @Test
    fun anAbsoluteFormTargetNamesTheAuthorityAndHostStaysAField() {
        assertEquals("a.example b.example", authority("GET http://a.example/x HTTP/1.1", "Host: b.example"))
        assertEquals("a.example:81 a.example", authority("GET http://a.example:81?q=/@c HTTP/1.1", "Host: a.example"))
        assertEquals("[::1] -", authority("GET http://[::1] HTTP/1.0"))
    }

    @Test
    fun aConnectNamesItsTarget() = assertEquals("a:443 b", authority("CONNECT a:443 HTTP/1.1", "Host: b"))

    @Test
    fun hostNamesItWhenTheTargetDoesNot() {
        assertEquals("b.example:80 b.example:80", authority("GET /x HTTP/1.1", "X: y", "Host: b.example:80"))
        assertEquals("b b", authority("OPTIONS * HTTP/1.1", "Host: b"))
    }

    @Test
    fun aRequestMayNameNone() {
        assertEquals("RequestAuthority.Unnamed -", authority("GET / HTTP/1.0"))
        // An empty Host names none, and is refused: no request of this library's server names an empty host.
        assertTrue("Http1/Host/InvalidHost" in authority("GET / HTTP/1.1", "Host:"))
        assertEquals("RequestAuthority.Unnamed b", authority("GET urn:x HTTP/1.1", "Host: b"))
    }

    // RFC 3986 section 3.2.3: a colon with no port names none, whether Host or the target says it; the authority handed up has none.
    @Test
    fun anEmptyPortIsNoPort() {
        assertEquals("b.example b.example:", authority("GET /x HTTP/1.1", "Host: b.example:"))
        assertEquals("[::1] [::1]:", authority("GET /x HTTP/1.1", "Host: [::1]:"))
        assertEquals("a.example b", authority("GET http://a.example:/x HTTP/1.1", "Host: b"))
        assertEquals("a:443 b", authority("CONNECT a:443 HTTP/1.1", "Host: b"))
    }

    // The parser is one for the connection: what an earlier head named is no later one's.
    @Test
    fun eachRequestIsReadForItself() {
        val parser = RequestParser(HeadLimits.Default)
        val b = offer(bytes("GET http://a/ HTTP/1.1\r\nHost: b\r\n\r\nGET / HTTP/1.1\r\nHost: c\r\n\r\nGET / HTTP/1.0\r\n\r\n"))
        val seen = List(3) { parser.parse(b, { "MORE" }, { it.authority.toString() }, { it.toString() }) }
        assertEquals(listOf("a", "c", "RequestAuthority.Unnamed"), seen)
    }

    // This side never sends a Host it would refuse to read.
    @Test
    fun aHostThatIsNoAuthorityIsNotSent() {
        for (host in listOf("u@h", "0x7f.1", "h:99999", "a..b", "", ":8080")) {
            assertFailsWith<InvalidSyntax>(host) {
                H1Writer.write(requestHead(Method.Get, "/", "host" to host), BufferFactory.managed().allocate(256.bytes))
            }
        }
    }

    // RFC 9112 section 3.2.2: a request for a URL names its host there; a Host that names another is one a proxy and a server read differently.
    @Test
    fun aHostThatIsNotTheTargetsAuthorityIsNotSent() {
        fun send(
            target: String,
            host: String,
        ) = H1Writer.write(requestHead(Method.Get, target, "host" to host), BufferFactory.managed().allocate(256.bytes))
        for ((target, host) in listOf(
            "http://a.example/x" to "b.example",
            "http://a.example/x" to "a.example:81",
            "https://a.example/" to "a.example:80",
        )) {
            assertFailsWith<InvalidSyntax>("$target $host") { send(target, host) }
        }
        for ((target, host) in listOf(
            "http://a.example/x" to "A.Example",
            "http://a.example/x" to "a.example:80",
            "https://a.example:443/" to "a.example",
            "/x" to "b",
        )) {
            send(target, host)
        }
    }
}

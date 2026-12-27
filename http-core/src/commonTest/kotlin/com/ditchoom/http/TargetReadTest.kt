package com.ditchoom.http

import com.ditchoom.address.Host
import com.ditchoom.address.HostParse
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.managed
import com.ditchoom.sansio.FieldName
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** A target is read once: its form and the authority it names (RFC 9112 section 3.2), and an authority is a host and a port wherever it is read. */
@OptIn(InternalHttpApi::class, ExperimentalHttpApi::class)
class TargetReadTest {
    private fun fields(vararg pairs: Pair<String, String>): FieldList {
        val list = FieldList(BufferFactory.managed())
        for ((name, value) in pairs) list.add(FieldName(name), value)
        return list
    }

    private fun parts(text: String): String = with(AbsoluteTarget.of(Method.Get, RequestTarget(text))) { "$scheme|$authority|$path" }

    @Test
    fun anAbsoluteTargetIsItsSchemeItsAuthorityAndItsPath() {
        assertEquals("http|a|/x?y", parts("http://a/x?y"))
        assertEquals("https|a:8443|/", parts("HTTPS://a:8443"))
        assertEquals("http|a|/?x=/", parts("http://a?x=/"))
        assertEquals("http|a|/?x=@b", parts("http://a?x=@b"))
        assertEquals("http|[::1]:80|/", parts("http://[::1]:80/"))
        assertEquals("ftp|a|/f", parts("ftp://a/f"))
        // RFC 3986 section 3.2.3: a colon with no port is no port, and the authority handed up has none.
        assertEquals("http|a|/", parts("http://a:/"))
        assertEquals("https|[::1]|/x", parts("https://[::1]:/x"))
        assertEquals("urn|RequestAuthority.Unnamed|x:y", parts("urn:x:y"))
    }

    // RFC 9110 sections 4.2.1 and 4.2.4: an http URI names a host, and user information is an error.
    @Test
    fun aHeadCannotHoldAnAbsoluteTargetWhoseAuthorityIsNone() {
        for (text in listOf(
            "http://u@h/",
            "http://u:p@h",
            "http://",
            "http:///x",
            "http:/x",
            "http:x",
            "http://?x",
            "http://:80/",
            "http://a:0/",
            "http://a:65536/",
            "http://a..b/",
            "http://0x7f.0.0.1/",
            "http://127.1/",
            "http://[::1",
            "http://[zz]/",
            "http://[::1]x/",
            "ftp://u@h/",
        )) {
            assertFailsWith<InvalidSyntax>(text) { RequestHead(Method.Get, RequestTarget(text), HttpVersion.Http11, fields()) }
            assertFailsWith<InvalidSyntax>(text) { AbsoluteTarget.of(Method.Get, RequestTarget(text)) }
        }
        assertEquals(TargetForm.Absolute, TargetForm.of(Method.Get, RequestTarget("http://a?x=@b")))
        assertFailsWith<InvalidSyntax> { AbsoluteTarget.of(Method.Get, RequestTarget("/a")) }
    }

    // What is an Authority is a host Host.parse reads and a port: no other characters of RFC 3986 reg-name, no label or port out of bounds.
    @Test
    fun anAuthorityHoldsAHostTheAddressParserReads() {
        for (text in listOf("a", "a.", "a_b:1", "127.0.0.1:65535", "[2001:db8::1]", "x.example:080", "a:", "[::1]:")) {
            assertIs<HostParse.Parsed>(
                Host.parse(if (text.startsWith('[')) text.substringBefore("]") + "]" else text.substringBefore(':')),
                text,
            )
            assertEquals(text, Authority(text).text)
        }
        for (text in listOf(
            "",
            "a=b",
            "a~b",
            "a%41",
            "0.0.0.0=5000",
            ".a",
            "a..b",
            "a..",
            "a".repeat(64),
            "a:0",
            "a:65536",
            "a:1a",
            "[a]",
            "[::1",
            "::1",
            ":1",
        )) {
            assertFailsWith<InvalidSyntax>(text) { Authority(text) }
        }
    }

    @Test
    fun authoritiesAgreeOnTheHostAndThePortTheyName() {
        fun agree(
            a: String,
            b: String,
            scheme: String = "https",
        ): Boolean {
            val held = fields("a" to a, "b" to b)
            val port = AuthorityRules.defaultPort(scheme)
            val answer =
                held.valueBytes(0) { left, from, to ->
                    held.valueBytes(
                        1,
                    ) { right, otherFrom, otherTo -> AuthorityRules.agree(left, from, to, right, otherFrom, otherTo, port) }
                }
            assertEquals(answer, held.valueBytes(1) { right, from, to -> AuthorityRules.agree(a, right, from, to, port) }, "$a $b")
            return answer
        }
        assertTrue(agree("a.example", "A.EXAMPLE"))
        assertTrue(agree("a", "a:443"))
        assertTrue(agree("a:0443", "a"))
        assertTrue(agree("a:80", "a", scheme = "http"))
        assertTrue(agree("a:1", "a:1", scheme = "foo"))
        assertFalse(agree("a", "a:80"))
        assertFalse(agree("a", "a:443", scheme = "foo"))
        assertFalse(agree("a", "b"))
        assertFalse(agree("a", "a."))
        assertFalse(agree("a", "ab"))
        assertFalse(agree("a:1", "a:2"))
        assertFalse(agree("a", "u@a"))
        // An empty port is none.
        assertTrue(agree("a:", "a"))
        assertTrue(agree("a:", "a:443"))
        assertTrue(agree("a", "a:", scheme = "http"))
        assertFalse(agree("a:", "a:80"))
        assertTrue(agree("a:", "a:", scheme = "foo"))
    }

    @Test
    fun anEmptyPortIsNoPortInEveryPlaceAnAuthorityIsRead() {
        assertEquals("a", RequestAuthority.of("a:").authority.text)
        assertEquals("[::1]", RequestAuthority.of("[::1]:").authority.text)
        assertEquals("a:8", RequestAuthority.of("a:8").authority.text)
        assertFailsWith<InvalidSyntax> { RequestAuthority.of("a::") }
        assertFailsWith<InvalidSyntax> { RequestAuthority.of(":") }
        val held = fields("host" to "a.example:")
        assertEquals(
            "a.example",
            held.valueBytes(0) { octets, from, to -> (RequestAuthority.of(octets, from, to) as RequestAuthority.Named).authority.text },
        )
        assertTrue(held.valueBytes(0) { octets, from, to -> AuthorityRules.isAuthority(octets, from, to) })
        AuthorityRules.checkSent(held)
        // A CONNECT asks for a port; an empty one is none.
        assertFailsWith<InvalidSyntax> { RequestHead(Method.Connect, RequestTarget("a:"), HttpVersion.Http11, fields()) }
        assertEquals(TargetForm.Authority, TargetForm.of(Method.Connect, RequestTarget("a:1")))
    }

    // RFC 9113 section 8.3.1, RFC 9114 section 4.3.1, RFC 9112 section 3.2.4: the server as a whole is `*`, whatever the form of the request.
    @Test
    fun anOptionsForAUrlWithNoPathAsksForTheServerAsAWhole() {
        fun path(
            method: Method,
            text: String,
        ) = AbsoluteTarget.of(method, RequestTarget(text)).path.text
        assertEquals("*", path(Method.Options, "http://a"))
        assertEquals("*", path(Method.Options, "https://a:8443"))
        assertEquals("/", path(Method.Options, "http://a/"))
        assertEquals("/?x", path(Method.Options, "http://a?x"))
        assertEquals("/x", path(Method.Options, "http://a/x"))
        assertEquals("/", path(Method.Get, "http://a"))
        assertEquals("/", path(Method.Head, "http://a"))
    }

    // RFC 9112 section 3.2.2: a request for a URL names its host there, and Host names the same one.
    @Test
    fun aRequestWhoseTargetAndHostNameAnotherAuthorityIsNotSent() {
        fun head(
            target: String,
            host: String,
        ) = RequestHead(Method.Get, RequestTarget(target), HttpVersion.Http11, fields("Host" to host))
        AuthorityRules.checkSent(head("http://a/x", "a"))
        AuthorityRules.checkSent(head("http://a/x", "A:80"))
        AuthorityRules.checkSent(head("https://a:443/x", "a"))
        AuthorityRules.checkSent(head("http://a:/x", "a:"))
        AuthorityRules.checkSent(head("/x", "anything"))
        for ((target, host) in listOf(
            "http://a/x" to "b",
            "http://a/x" to "a:81",
            "https://a/x" to "a:80",
            "http://a/x" to "",
            "http://a./x" to "a",
        )) {
            assertEquals(
                SyntaxKind.FieldValue,
                assertFailsWith<InvalidSyntax>("$target $host") { AuthorityRules.checkSent(head(target, host)) }.kind,
            )
        }
    }

    @Test
    fun aRequestThatIsSentHasOneHostThatIsAnAuthority() {
        AuthorityRules.checkSent(fields("x" to "u@h"))
        AuthorityRules.checkSent(fields("Host" to "a:1", "x" to "y"))
        // Our own client sends no empty host either: nothing, a blank, a port alone (the server table is BadMessageRows, whose host rows these are).
        for (host in listOf("", " ", ":8080")) {
            val refused = assertFailsWith<InvalidSyntax>("[$host]") { AuthorityRules.checkSent(fields("host" to host)) }
            assertEquals(SyntaxKind.FieldValue, refused.kind)
        }
        for (target in listOf("http://:8080/x", "https://:443")) {
            assertFailsWith<InvalidSyntax>(target) {
                AuthorityRules.checkSent(RequestHead(Method.Get, RequestTarget(target), HttpVersion.Http11, fields("Host" to "h")))
            }
        }
        assertEquals(SyntaxKind.FieldValue, assertFailsWith<InvalidSyntax> { AuthorityRules.checkSent(fields("host" to "u@h")) }.kind)
        assertEquals(1, assertFailsWith<InvalidSyntax> { AuthorityRules.checkSent(fields("host" to "h", "host" to "h")) }.offset)
    }
}

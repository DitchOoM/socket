package com.ditchoom.http.h2

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The one authority a request is for: `:authority`, else Host, each read by the same host rules (RFC 9113 section 8.3.1, RFC 9110 section 7.2). */
internal class ServerAuthorityTest {
    private fun getWith(authority: String): ByteArray = bytes(0x82, 0x86, 0x84) + literal(":authority", authority)

    private fun refused(authority: String) {
        val rig = ServerRig(respond = Respond.With("ok"))
        rig.feed(headers(1, END_HEADERS or END_STREAM, getWith(authority)))
        assertEquals(H2Code.ProtocolError.wire, rig.resetCode(rig.frames(), 1), authority)
        assertTrue(rig.log.none { it.startsWith("request") }, "the handler never sees $authority: ${rig.log}")
    }

    @Test
    fun anAuthorityWithUserInformationIsAStreamError() {
        refused("u@h")
        refused("u:p@h:80")
    }

    @Test
    fun anAuthorityThatIsANumberInAnotherFormIsAStreamError() {
        refused("0x7f.0.0.1")
        refused("0x7f000001:80")
        refused("010.0.0.1")
        refused("127.1")
    }

    @Test
    fun anAuthorityWithAZoneOrTrailingDotsIsAStreamError() {
        refused("[fe80::1%25eth0]")
        refused("[::ffff:010.0.0.1]")
        refused("h..")
    }

    @Test
    fun aHostTheRulesAcceptIsServed() {
        for (authority in listOf("h", "h.", "127.0.0.1:8080", "[::1]:443", "example.com")) {
            val rig = ServerRig(respond = Respond.With("ok"))
            rig.feed(headers(1, END_HEADERS or END_STREAM, getWith(authority)))
            assertEquals(
                listOf("1:200"),
                rig.heads(rig.frames()).map { (s, f) ->
                    "$s:" +
                        (f.firstOrNull { it.first == ":status" }?.second ?: "-")
                },
                authority,
            )
        }
    }

    private val noAuthority = bytes(0x82, 0x87, 0x84)

    private fun read(vararg block: ByteArray): String {
        val rig = ServerRig(respond = Respond.With("ok"))
        rig.feed(headers(1, END_HEADERS or END_STREAM, *block))
        if (rig.authorities.isNotEmpty()) return rig.authorities.single()
        return "reset ${rig.resetCode(rig.frames(), 1)}"
    }

    private val malformed = "reset ${H2Code.ProtocolError.wire}"

    @Test
    fun hostNamesTheAuthorityOfARequestWithoutTheOther() {
        assertEquals("h.example:8443", read(noAuthority, literal("host", "h.example:8443")))
        assertEquals("RequestAuthority.Unnamed", read(noAuthority))
        for (host in listOf(
            "0x7f.1",
            "u@h",
            "a..b",
            "h:99999",
            "a=b",
            "[::1",
        )) {
            assertEquals(malformed, read(noAuthority, literal("host", host)), host)
        }
    }

    @Test
    fun hostBesideTheOtherNamesTheSameHostAndPort() {
        val named = noAuthority + literal(":authority", "h.example")
        for (host in listOf("h.example", "H.Example", "h.example:443")) assertEquals("h.example", read(named, literal("host", host)), host)
        for (host in listOf("other.example", "h.example.", "h.example:80", "h.example:8443", "", "u@h.example")) {
            assertEquals(malformed, read(named, literal("host", host)), host)
        }
        // The default port is the scheme's.
        val plain = bytes(0x82, 0x86, 0x84) + literal(":authority", "h.example")
        assertEquals("h.example", read(plain, literal("host", "h.example:80")))
        assertEquals(malformed, read(plain, literal("host", "h.example:443")))
    }

    // RFC 3986 section 3.2.3: a colon with no port names none, and the authority handed up has none.
    @Test
    fun anEmptyPortIsNoPort() {
        assertEquals("h.example", read(noAuthority, literal("host", "h.example:")))
        assertEquals("h.example", read(noAuthority + literal(":authority", "h.example:")))
        assertEquals("[::1]", read(noAuthority + literal(":authority", "[::1]:")))
        val named = noAuthority + literal(":authority", "h.example:")
        assertEquals("h.example", read(named, literal("host", "h.example")))
        assertEquals("h.example", read(named, literal("host", "h.example:443")))
        assertEquals(malformed, read(named, literal("host", "h.example:80")))
    }

    @Test
    fun aSecondHostIsMalformedWhateverItSays() {
        assertEquals(malformed, read(noAuthority, literal("host", "h"), literal("host", "h")))
        assertEquals(malformed, read(noAuthority + literal(":authority", "h"), literal("host", "h"), literal("host", "h")))
    }
}

// Third-party notice: THIRD_PARTY_NOTICES/ietf-rfc.md
// Copied by hand from the IETF RFC code components named here: RFC 7541 (HPACK) Appendix A, the 61-entry static table.
// Code components of an RFC are under the Revised BSD licence (IETF Trust Legal Provisions s.4); the RFC text around them is not copied.
package com.ditchoom.http.h2

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.managed
import com.ditchoom.http.HeadLimits
import kotlin.test.Test
import kotlin.test.assertEquals

/** RFC 7541 Appendix A: each of the 61 static entries, decoded as an indexed field (§6.1), is the RFC's pair. */
class HpackStaticTableTest {
    private val appendixA =
        listOf(
            ":authority" to "",
            ":method" to "GET",
            ":method" to "POST",
            ":path" to "/",
            ":path" to "/index.html",
            ":scheme" to "http",
            ":scheme" to "https",
            ":status" to "200",
            ":status" to "204",
            ":status" to "206",
            ":status" to "304",
            ":status" to "400",
            ":status" to "404",
            ":status" to "500",
            "accept-charset" to "",
            "accept-encoding" to "gzip, deflate",
            "accept-language" to "",
            "accept-ranges" to "",
            "accept" to "",
            "access-control-allow-origin" to "",
            "age" to "",
            "allow" to "",
            "authorization" to "",
            "cache-control" to "",
            "content-disposition" to "",
            "content-encoding" to "",
            "content-language" to "",
            "content-length" to "",
            "content-location" to "",
            "content-range" to "",
            "content-type" to "",
            "cookie" to "",
            "date" to "",
            "etag" to "",
            "expect" to "",
            "expires" to "",
            "from" to "",
            "host" to "",
            "if-match" to "",
            "if-modified-since" to "",
            "if-none-match" to "",
            "if-range" to "",
            "if-unmodified-since" to "",
            "last-modified" to "",
            "link" to "",
            "location" to "",
            "max-forwards" to "",
            "proxy-authenticate" to "",
            "proxy-authorization" to "",
            "range" to "",
            "referer" to "",
            "refresh" to "",
            "retry-after" to "",
            "server" to "",
            "set-cookie" to "",
            "strict-transport-security" to "",
            "transfer-encoding" to "",
            "user-agent" to "",
            "vary" to "",
            "via" to "",
            "www-authenticate" to "",
        )

    @Test
    fun everyStaticEntryDecodesToAppendixA() {
        assertEquals(61, appendixA.size)
        val decoder = HpackDecoder(4096, HeadLimits.Default, BufferFactory.managed())
        for ((i, pair) in appendixA.withIndex()) {
            val block = bytes(0x80 or (i + 1))
            assertEquals(HpackDecoder.OK, decoder.decode(buffer(block), 0, 1, HpackDecoder.RAW), "index ${i + 1}")
            val f = decoder.fields
            assertEquals(pair, f.name(0).text to latin1(f.value(0)), "index ${i + 1}")
        }
        // One past the table, with the dynamic table empty, is a decoding error (§2.3.3).
        assertEquals(Rule.HPACK_INDEX, decoder.decode(buffer(bytes(0x80 or 62)), 0, 1, HpackDecoder.RAW))
    }
}

package com.ditchoom.http.h2

import com.ditchoom.sansio.testkit.conformance.CaseId
import com.ditchoom.sansio.testkit.conformance.ConformanceTable
import com.ditchoom.sansio.testkit.conformance.Ledger
import com.ditchoom.sansio.testkit.conformance.LedgerSuite
import com.ditchoom.sansio.testkit.conformance.ledger

/**
 * The H2 ledger: every RFC 9113 and RFC 7541 rule row of the client's table, by id. These ids are our own ([CaseId.Rfc], nothing
 * pinned; h2spec's cases are pinned in [H2SpecServerLedgerTest]); a row removed from the table without its line here, or a line
 * here whose row is gone, fails the build.
 */
internal class H2LedgerTest : LedgerSuite() {
    override val tables: List<ConformanceTable<*>> = listOf(ConformanceTest())

    override val ledger: Ledger =
        ledger("h2") {
            inProcess("h2", CaseId.Rfc(9113, "3.4", "first frame not SETTINGS"))
            inProcess("h2", CaseId.Rfc(9113, "4.2", "frame above MAX_FRAME_SIZE"))
            inProcess("h2", CaseId.Rfc(9113, "4.1", "unknown frame type ignored"))
            inProcess("h2", CaseId.Rfc(9113, "6.1", "DATA on stream 0"))
            inProcess("h2", CaseId.Rfc(9113, "6.1", "DATA padding too long"))
            inProcess("h2", CaseId.Rfc(9113, "6.1", "DATA before the response head"))
            inProcess("h2", CaseId.Rfc(9113, "5.1", "DATA on an idle stream"))
            inProcess("h2", CaseId.Rfc(9113, "6.2", "HEADERS on stream 0"))
            inProcess("h2", CaseId.Rfc(9113, "5.1.1", "HEADERS on an even (server) stream"))
            inProcess("h2", CaseId.Rfc(9113, "6.2", "HEADERS padding too long"))
            inProcess("h2", CaseId.Rfc(9113, "6.3", "PRIORITY ignored"))
            inProcess("h2", CaseId.Rfc(9113, "6.3", "PRIORITY on stream 0"))
            inProcess("h2", CaseId.Rfc(9113, "6.3", "PRIORITY of the wrong size"))
            inProcess("h2", CaseId.Rfc(9113, "6.4", "RST_STREAM on stream 0"))
            inProcess("h2", CaseId.Rfc(9113, "6.4", "RST_STREAM of the wrong size"))
            inProcess("h2", CaseId.Rfc(9113, "6.4", "RST_STREAM on an idle stream"))
            inProcess("h2", CaseId.Rfc(9113, "6.5", "SETTINGS not a multiple of 6"))
            inProcess("h2", CaseId.Rfc(9113, "6.5", "SETTINGS on a stream"))
            inProcess("h2", CaseId.Rfc(9113, "6.5", "SETTINGS ACK with a payload"))
            inProcess("h2", CaseId.Rfc(9113, "6.5.2", "ENABLE_PUSH = 1 from a server"))
            inProcess("h2", CaseId.Rfc(9113, "6.5.2", "MAX_FRAME_SIZE below 2^14"))
            inProcess("h2", CaseId.Rfc(9113, "6.5.2", "MAX_FRAME_SIZE above 2^24-1"))
            inProcess("h2", CaseId.Rfc(9113, "6.5.2", "INITIAL_WINDOW_SIZE above 2^31-1"))
            inProcess("h2", CaseId.Rfc(9113, "6.5.2", "an unknown setting is ignored"))
            inProcess("h2", CaseId.Rfc(9113, "8.4", "PUSH_PROMISE with push disabled"))
            inProcess("h2", CaseId.Rfc(9113, "6.7", "PING of the wrong size"))
            inProcess("h2", CaseId.Rfc(9113, "6.7", "PING on a stream"))
            inProcess("h2", CaseId.Rfc(9113, "6.8", "GOAWAY on a stream"))
            inProcess("h2", CaseId.Rfc(9113, "6.8", "GOAWAY too short"))
            inProcess("h2", CaseId.Rfc(9113, "6.9", "WINDOW_UPDATE of 0 on the connection"))
            inProcess("h2", CaseId.Rfc(9113, "6.9", "WINDOW_UPDATE of 0 on a stream"))
            inProcess("h2", CaseId.Rfc(9113, "6.9.1", "connection window past 2^31-1"))
            inProcess("h2", CaseId.Rfc(9113, "6.9.1", "stream window past 2^31-1"))
            inProcess("h2", CaseId.Rfc(9113, "6.9", "WINDOW_UPDATE of the wrong size"))
            inProcess("h2", CaseId.Rfc(9113, "6.10", "CONTINUATION without a HEADERS"))
            inProcess("h2", CaseId.Rfc(9113, "6.10", "another frame inside a header block"))
            inProcess("h2", CaseId.Rfc(9113, "6.10", "CONTINUATION of another stream"))
            inProcess("h2", CaseId.Rfc(9113, "4.2", "a DATA frame of exactly MAX_FRAME_SIZE is read whole however it arrives"))
            inProcess(
                "h2",
                CaseId.Rfc(9113, "6.10", "a header block of 12000 bytes continued across frames is decoded whole however it arrives"),
            )
            inProcess("h2", CaseId.Rfc(9113, "8.3.2", "no :status"))
            inProcess("h2", CaseId.Rfc(9113, "8.3.2", "two :status"))
            inProcess("h2", CaseId.Rfc(9113, "8.3.2", ":status not three digits"))
            inProcess("h2", CaseId.Rfc(9113, "8.6", "101 is not allowed"))
            inProcess("h2", CaseId.Rfc(9113, "8.3", "a request pseudo-field in a response"))
            inProcess("h2", CaseId.Rfc(9113, "8.3", "a pseudo-field after a regular one"))
            inProcess("h2", CaseId.Rfc(9113, "8.2.1", "an upper-case name"))
            inProcess("h2", CaseId.Rfc(9113, "8.2.1", "a value with a leading space"))
            inProcess("h2", CaseId.Rfc(9113, "8.2.1", "a value with CR LF"))
            inProcess("h2", CaseId.Rfc(9113, "8.2.2", "a connection-specific field"))
            inProcess("h2", CaseId.Rfc(9113, "8.2.2", "transfer-encoding"))
            inProcess("h2", CaseId.Rfc(9113, "8.1.1", "content shorter than content-length"))
            inProcess("h2", CaseId.Rfc(9113, "8.1.1", "content longer than content-length"))
            inProcess("h2", CaseId.Rfc(9113, "8.1.1", "content-length without content"))
            inProcess("h2", CaseId.Rfc(9113, "8.1.1", "content-lengths that disagree"))
            inProcess("h2", CaseId.Rfc(9113, "8.1", "trailers that do not end the stream"))
            inProcess("h2", CaseId.Rfc(9113, "8.1", "a 1xx that ends the stream"))
            inProcess("h2", CaseId.Rfc(9113, "8.1", "pseudo-fields in trailers"))
            inProcess("h2", CaseId.Rfc(7541, "2.3.3", "index 0"))
            inProcess("h2", CaseId.Rfc(7541, "2.3.3", "index past both tables"))
            inProcess("h2", CaseId.Rfc(7541, "5.1", "an integer cut short"))
            inProcess("h2", CaseId.Rfc(7541, "5.1", "an integer too large"))
            inProcess("h2", CaseId.Rfc(7541, "5.2", "a string past the block"))
            inProcess("h2", CaseId.Rfc(7541, "5.2", "Huffman padding not all ones"))
            inProcess("h2", CaseId.Rfc(7541, "5.2", "Huffman padding past 7 bits"))
            inProcess("h2", CaseId.Rfc(7541, "5.2", "EOS inside a Huffman string"))
            inProcess("h2", CaseId.Rfc(7541, "4.2", "table size above the setting"))
            inProcess("h2", CaseId.Rfc(7541, "4.2", "table size update after a field"))
            inProcess("h2", CaseId.Rfc(7541, "4.2", "table size update at the start"))
            inProcess("h2", CaseId.Rfc(9113, "6.10", "PRIORITY inside a header block"))
            inProcess("h2", CaseId.Rfc(9113, "6.10", "HEADERS of another stream inside a header block"))
            inProcess("h2", CaseId.Rfc(9113, "4.3", "an unknown frame inside a header block"))
            inProcess("h2", CaseId.Rfc(9113, "6.3", "PRIORITY depending on its own stream is ignored"))
            inProcess("h2", CaseId.Rfc(9113, "6.2", "HEADERS with a priority depending on its own stream"))
            inProcess("h2", CaseId.Rfc(9113, "6.5.2", "ENABLE_PUSH = 2"))
            inProcess("h2", CaseId.Rfc(9113, "8.2.1", "an unknown pseudo-field"))
            inProcess("h2", CaseId.Rfc(9113, "8.1.1", "content shorter than content-length over two DATA frames"))
            inProcess("h2", CaseId.Rfc(7541, "2.3.3", "a literal with an index past both tables"))
            inProcess("h2", CaseId.Rfc(9113, "7", "RST_STREAM with an unknown error code"))
            inProcess("h2", CaseId.Rfc(9113, "7", "GOAWAY with an unknown error code"))
        }
}

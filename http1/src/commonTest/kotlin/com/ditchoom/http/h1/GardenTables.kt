// Third-party notice: THIRD_PARTY_NOTICES/http-garden.md
package com.ditchoom.http.h1

import com.ditchoom.http.h1.testkit.wire
import com.ditchoom.sansio.testkit.conformance.Case
import com.ditchoom.sansio.testkit.conformance.CaseId
import com.ditchoom.sansio.testkit.conformance.ConformanceTable
import com.ditchoom.sansio.testkit.conformance.Step
import com.ditchoom.sansio.testkit.conformance.WorkBudget
import com.ditchoom.sansio.testkit.conformance.script

/**
 * An HTTP Garden finding ([group] `server`, `transducer`, `bonus` or `bonus2`, and its [number] in TROPHIES.md): the Garden is a
 * GPL-3.0 project, so only its names are used (the ids); every row below is written from the behaviour the entry describes.
 */
internal class GardenId(
    val group: String,
    val number: Int,
) : CaseId.External {
    override val suite: String get() = "http-garden"
    override val source: String = "GardenId(\"$group\", $number)"

    override fun equals(other: Any?): Boolean = other is GardenId && other.source == source

    override fun hashCode(): Int = source.hashCode()

    override fun toString(): String = source
}

/**
 * One byte stream and what a strict RFC 9112 reader makes of it: [request] as a server reads it, [response] as a client reads the
 * answer to one GET. A side that is null has no such reading (a request-only rule). [garden] names the findings of the Garden the
 * stream stands for; [lenient] says why a row is pinned to something other than the strict reading.
 */
internal class GardenRow(
    val name: String,
    val garden: List<GardenId>,
    val request: String?,
    val server: WireTrace?,
    val response: String?,
    val client: WireTrace?,
) {
    val id: CaseId get() = CaseId.Rfc(9112, "garden", name)
}

private fun s(vararg n: Int) = n.map { GardenId("server", it) }

private fun t(vararg n: Int) = n.map { GardenId("transducer", it) }

private const val GET = "GET / HTTP/1.1\r\nHost: a\r\n"
private const val POST = "POST / HTTP/1.1\r\nHost: a\r\n"
private const val CHUNKED_POST = "${POST}Transfer-Encoding: chunked\r\n\r\n"
private const val OK = "HTTP/1.1 200 OK\r\n"
private const val CHUNKED_OK = "${OK}Transfer-Encoding: chunked\r\n\r\n"

private val refused = WireTrace(emptyList(), WireEnd.Refused)
private val getMessage = WireMessage("GET / 1", listOf("host: a"), "")
private val chunkedPost = WireMessage("POST / 1", listOf("host: a", "transfer-encoding: chunked"), "")
private val chunkedOk = WireMessage("1 200", listOf("transfer-encoding: chunked"), "")

private fun refusedAfter(vararg m: WireMessage) = WireTrace(m.toList(), WireEnd.Refused)

private fun accepted(vararg m: WireMessage) = WireTrace(m.toList(), WireEnd.Accepted)

private fun row(
    name: String,
    garden: List<GardenId>,
    request: String?,
    server: WireTrace?,
    response: String? = null,
    client: WireTrace? = null,
) = GardenRow(name, garden, request, server, response, client)

/** The rows, written from the behaviours the Garden's entries describe, to the strict rules of RFC 9110 and 9112. */
internal val gardenRows: List<GardenRow> =
    listOf(
        // ── chunk sizes: RFC 9112 section 7.1 (HEXDIG only) ───────────────────────────────────────────────────────
        row(
            "chunk size with 0x",
            s(1, 25) + t(2, 7, 19),
            "${CHUNKED_POST}0x1\r\nA\r\n0\r\n\r\n",
            refusedAfter(chunkedPost),
            "${CHUNKED_OK}0x1\r\nA\r\n0\r\n\r\n",
            refusedAfter(chunkedOk),
        ),
        row(
            "chunk size with underscore",
            s(1, 22) + t(2, 7),
            "${CHUNKED_POST}2_5\r\nA\r\n0\r\n\r\n",
            refusedAfter(chunkedPost),
            "${CHUNKED_OK}2_5\r\nA\r\n0\r\n\r\n",
            refusedAfter(chunkedOk),
        ),
        row(
            "chunk size with plus",
            s(1, 25) + t(19),
            "${CHUNKED_POST}+1\r\nA\r\n0\r\n\r\n",
            refusedAfter(chunkedPost),
            "${CHUNKED_OK}+1\r\nA\r\n0\r\n\r\n",
            refusedAfter(chunkedOk),
        ),
        row(
            "chunk size with minus",
            s(1, 25) + t(19),
            "${CHUNKED_POST}-1\r\nA\r\n0\r\n\r\n",
            refusedAfter(chunkedPost),
            "${CHUNKED_OK}-1\r\nA\r\n0\r\n\r\n",
            refusedAfter(chunkedOk),
        ),
        row(
            "chunk size then garbage",
            s(22) + t(2, 7),
            "${CHUNKED_POST}3kg\r\nABC\r\n0\r\n\r\n",
            refusedAfter(chunkedPost),
            "${CHUNKED_OK}3kg\r\nABC\r\n0\r\n\r\n",
            refusedAfter(chunkedOk),
        ),
        row(
            "empty chunk size",
            s(17),
            "${CHUNKED_POST}\r\n0\r\n\r\n",
            refusedAfter(chunkedPost),
            "${CHUNKED_OK}\r\n0\r\n\r\n",
            refusedAfter(chunkedOk),
        ),
        row(
            "space before chunk size",
            t(24),
            "$CHUNKED_POST 1\r\nA\r\n0\r\n\r\n",
            refusedAfter(chunkedPost),
            "$CHUNKED_OK 1\r\nA\r\n0\r\n\r\n",
            refusedAfter(chunkedOk),
        ),
        row(
            "chunk size ended by CR and a byte",
            s(31),
            "${CHUNKED_POST}1\rXA\r\n0\r\n\r\n",
            refusedAfter(chunkedPost),
            "${CHUNKED_OK}1\rXA\r\n0\r\n\r\n",
            refusedAfter(chunkedOk),
        ),
        row(
            "chunk size ended by bare LF",
            t(13, 16),
            "${CHUNKED_POST}1\nA\r\n0\r\n\r\n",
            refusedAfter(chunkedPost),
            "${CHUNKED_OK}1\nA\r\n0\r\n\r\n",
            refusedAfter(chunkedOk),
        ),
        row(
            "CR in the blank of a chunk extension",
            s(36) + t(3),
            "${CHUNKED_POST}1\r;a=b\r\nA\r\n0\r\n\r\n",
            refusedAfter(chunkedPost),
            "${CHUNKED_OK}1\r;a=b\r\nA\r\n0\r\n\r\n",
            refusedAfter(chunkedOk),
        ),
        row(
            "chunk data longer than its size",
            s(39),
            "${CHUNKED_POST}1\r\nA~~0\r\n\r\n",
            refusedAfter(WireMessage("POST / 1", listOf("host: a", "transfer-encoding: chunked"), "A")),
            "${CHUNKED_OK}1\r\nA~~0\r\n\r\n",
            refusedAfter(WireMessage("1 200", listOf("transfer-encoding: chunked"), "A")),
        ),
        row(
            "last chunk ended by two other bytes",
            s(39) + t(17),
            "${CHUNKED_POST}0\r\n~~\r\n\r\n",
            refusedAfter(chunkedPost),
            "${CHUNKED_OK}0\r\n~~\r\n\r\n",
            refusedAfter(chunkedOk),
        ),
        row(
            "valid chunk extensions",
            emptyList(),
            "${CHUNKED_POST}1;a=b;c=\"d e\"\r\nA\r\n0;x\r\n\r\n",
            accepted(WireMessage("POST / 1", listOf("host: a", "transfer-encoding: chunked"), "A")),
            "${CHUNKED_OK}1;a=b;c=\"d e\"\r\nA\r\n0;x\r\n\r\n",
            accepted(WireMessage("1 200", listOf("transfer-encoding: chunked"), "A")),
        ),
        row("invalid chunk then a request", s(47), "${CHUNKED_POST}z\r\n$GET\r\n", refusedAfter(chunkedPost)),
        // ── Content-Length: RFC 9110 section 8.6 (1*DIGIT) ────────────────────────────────────────────────────────
        row("length with underscore", s(10), "${POST}Content-Length: 2_5\r\n\r\n", refused, "${OK}Content-Length: 2_5\r\n\r\n", refused),
        row("length with plus", s(10, 32), "${POST}Content-Length: +1\r\n\r\nA", refused, "${OK}Content-Length: +1\r\n\r\nA", refused),
        row("length with minus", s(10, 26, 32), "${POST}Content-Length: -1\r\n\r\n", refused, "${OK}Content-Length: -1\r\n\r\n", refused),
        row("length in hex", s(32) + t(1), "${POST}Content-Length: 0x1\r\n\r\nA", refused, "${OK}Content-Length: 0x1\r\n\r\nA", refused),
        row("length empty", s(16, 38) + t(5), "${POST}Content-Length:\r\n\r\n", refused, "${OK}Content-Length:\r\n\r\n", refused),
        row(
            "length empty then a length",
            s(42) + t(11),
            "${POST}Content-Length:\r\nContent-Length: 1\r\n\r\nA",
            refused,
            "${OK}Content-Length:\r\nContent-Length: 1\r\n\r\nA",
            refused,
        ),
        row(
            "length then a prefix of digits",
            s(29),
            "${POST}Content-Length: 1x\r\n\r\nA",
            refused,
            "${OK}Content-Length: 1x\r\n\r\nA",
            refused,
        ),
        row(
            "length with a blank in it",
            s(29),
            "${POST}Content-Length: 1 1\r\n\r\nA",
            refused,
            "${OK}Content-Length: 1 1\r\n\r\nA",
            refused,
        ),
        row(
            "two different lengths, first shorter",
            s(23) + t(22),
            "${POST}Content-Length: 1\r\nContent-Length: 3\r\n\r\nABC",
            refused,
            "${OK}Content-Length: 1\r\nContent-Length: 3\r\n\r\nABC",
            refused,
        ),
        row(
            "two different lengths, last shorter",
            s(33) + t(22),
            "${POST}Content-Length: 3\r\nContent-Length: 1\r\n\r\nABC",
            refused,
            "${OK}Content-Length: 3\r\nContent-Length: 1\r\n\r\nABC",
            refused,
        ),
        // RFC 9110 section 8.6 lets a recipient combine identical values: we read them as one length.
        row(
            "two equal lengths",
            s(23, 33) + t(22),
            "${POST}Content-Length: 1\r\nContent-Length: 1\r\n\r\nA",
            accepted(WireMessage("POST / 1", listOf("host: a", "content-length: 1", "content-length: 1"), "A")),
            "${OK}Content-Length: 1\r\nContent-Length: 1\r\n\r\nA",
            accepted(WireMessage("1 200", listOf("content-length: 1", "content-length: 1"), "A")),
        ),
        // RFC 9112 section 2.2: a server SHOULD ignore at least one empty line before a request-line.
        row("an empty line before the request line", emptyList(), "\r\n$GET\r\n", accepted(getMessage)),
        row(
            "leading zeros are decimal",
            s(32),
            "${POST}Content-Length: 010\r\n\r\n0123456789",
            accepted(WireMessage("POST / 1", listOf("host: a", "content-length: 010"), "0123456789")),
            "${OK}Content-Length: 010\r\n\r\n0123456789",
            accepted(WireMessage("1 200", listOf("content-length: 010"), "0123456789")),
        ),
        // ── Transfer-Encoding: RFC 9112 section 6.1, 6.3 ──────────────────────────────────────────────────────────
        // RFC 9110 section 5.6.1.2: a recipient MUST parse and ignore empty list elements, so ",chunked" IS "chunked": the body is read as chunks.
        row(
            "coding list starts with a comma",
            s(21) + t(9, 18),
            "${POST}Transfer-Encoding: ,chunked\r\n\r\n1\r\nA\r\n0\r\n\r\n",
            accepted(WireMessage("POST / 1", listOf("host: a", "transfer-encoding: ,chunked"), "A")),
            "${OK}Transfer-Encoding: ,chunked\r\n\r\n1\r\nA\r\n0\r\n\r\n",
            accepted(WireMessage("1 200", listOf("transfer-encoding: ,chunked"), "A")),
        ),
        row(
            "coding list ends with a comma",
            s(21),
            "${POST}Transfer-Encoding: chunked,\r\n\r\n1\r\nA\r\n0\r\n\r\n",
            accepted(WireMessage("POST / 1", listOf("host: a", "transfer-encoding: chunked,"), "A")),
            "${OK}Transfer-Encoding: chunked,\r\n\r\n1\r\nA\r\n0\r\n\r\n",
            accepted(WireMessage("1 200", listOf("transfer-encoding: chunked,"), "A")),
        ),
        row(
            "two chunked fields",
            s(11) + t(25),
            "${POST}Transfer-Encoding: chunked\r\nTransfer-Encoding: chunked\r\n\r\n0\r\n\r\n",
            refused,
            "${OK}Transfer-Encoding: chunked\r\nTransfer-Encoding: chunked\r\n\r\n0\r\n\r\n",
            refused,
        ),
        row(
            "unknown coding",
            s(44),
            "${POST}Transfer-Encoding: foo\r\n\r\n0\r\n\r\n",
            refused,
            "${OK}Transfer-Encoding: foo\r\n\r\nA",
            refused,
        ),
        row(
            "length and an unknown coding",
            t(15),
            "${POST}Content-Length: 4\r\nTransfer-Encoding: foo\r\n\r\n0\r\n\r\n",
            refused,
            "${OK}Content-Length: 4\r\nTransfer-Encoding: foo\r\n\r\n0\r\n\r\n",
            refused,
        ),
        row(
            "chunked with an extra CRLF before the last chunk",
            t(17),
            "${CHUNKED_POST}1\r\nA\r\n\r\n0\r\n\r\n",
            refusedAfter(WireMessage("POST / 1", listOf("host: a", "transfer-encoding: chunked"), "A")),
            "${CHUNKED_OK}1\r\nA\r\n\r\n0\r\n\r\n",
            refusedAfter(WireMessage("1 200", listOf("transfer-encoding: chunked"), "A")),
        ),
        // ── field lines: RFC 9112 section 5, RFC 9110 section 5.5 ─────────────────────────────────────────────────
        row(
            "NUL in a value",
            s(2, 35, 43) + t(12, 20),
            "${GET}X: v\u0000alue\r\n\r\n",
            refused,
            "${OK}X: v\u0000alue\r\nContent-Length: 0\r\n\r\n",
            refused,
        ),
        row(
            "NUL ends a value",
            s(43),
            "${GET}X: value\u0000\r\n\r\n",
            refused,
            "${OK}X: value\u0000\r\nContent-Length: 0\r\n\r\n",
            refused,
        ),
        row(
            "CR in a value",
            s(2, 13, 34) + t(10),
            "${GET}X: v\ralue\r\n\r\n",
            refused,
            "${OK}X: v\ralue\r\nContent-Length: 0\r\n\r\n",
            refused,
        ),
        row(
            "bare LF in a value",
            s(2) + t(16, 20),
            "${GET}X: v\nalue\r\n\r\n",
            refused,
            "${OK}X: v\nalue\r\nContent-Length: 0\r\n\r\n",
            refused,
        ),
        row(
            "CR then a byte ends the head",
            s(30),
            "${GET}\rXGET / HTTP/1.1\r\nHost: a\r\n\r\n",
            refused,
            "${OK}Content-Length: 0\r\n\rXHTTP/1.1 200 OK\r\n\r\n",
            refused,
        ),
        row("space before the colon", s(3, 20), "${POST}Content-Length : 1\r\n\r\nA", refused, "${OK}Content-Length : 1\r\n\r\nA", refused),
        row(
            "no-break space ends a name",
            s(20),
            "${GET}X\u00a0: v\r\n\r\n",
            refused,
            "${OK}X\u00a0: v\r\nContent-Length: 0\r\n\r\n",
            refused,
        ),
        row("blank before the first field", s(4), "GET / HTTP/1.1\r\n Host: a\r\n\r\n", refused, "$OK Content-Length: 0\r\n\r\n", refused),
        row("obs-fold", s(37), "${GET}X: a\r\n b\r\n\r\n", refused, "${OK}X: a\r\n b\r\nContent-Length: 0\r\n\r\n", refused),
        row(
            "a name continued on the next line",
            s(37),
            "${POST}Content-\r\n Length: 1\r\n\r\nA",
            refused,
            "${OK}Content-\r\n Length: 1\r\n\r\nA",
            refused,
        ),
        row(
            "tab between the name and the colon",
            s(3),
            "${POST}Content-Length\t: 1\r\n\r\nA",
            refused,
            "${OK}Content-Length\t: 1\r\n\r\nA",
            refused,
        ),
        row("empty name", s(18, 27), "$GET: v\r\nX: y\r\n\r\n", refused, "$OK: v\r\nContent-Length: 0\r\n\r\n", refused),
        row("no colon", s(14, 28) + t(14), "${GET}Host a\r\n\r\n", refused, "${OK}X y\r\nContent-Length: 0\r\n\r\n", refused),
        row("a name with a blank", s(14), "${GET}X Y: v\r\n\r\n", refused, "${OK}X Y: v\r\nContent-Length: 0\r\n\r\n", refused),
        row("a name with a bracket", s(14) + t(6), "${GET}X[Y: v\r\n\r\n", refused, "${OK}X[Y: v\r\nContent-Length: 0\r\n\r\n", refused),
        row(
            "a name with a control octet",
            s(14),
            "${GET}X\u0001Y: v\r\n\r\n",
            refused,
            "${OK}X\u0001Y: v\r\nContent-Length: 0\r\n\r\n",
            refused,
        ),
        row(
            "a name with an octet above 127",
            s(8) + t(6),
            "${GET}X\u00e9: v\r\n\r\n",
            refused,
            "${OK}X\u00e9: v\r\nContent-Length: 0\r\n\r\n",
            refused,
        ),
        row(
            "vertical tab and form feed before a value",
            s(19),
            "${GET}X:\u000b\u000cv\r\n\r\n",
            refused,
            "${OK}X:\u000b\u000cv\r\nContent-Length: 0\r\n\r\n",
            refused,
        ),
        row(
            "no-break space around a value is content",
            s(12, 41, 46),
            "${GET}X: \u00a0v\u00a0\r\n\r\n",
            accepted(WireMessage("GET / 1", listOf("host: a", "x: \u00a0v\u00a0"), "")),
            "${OK}X: \u00a0v\u00a0\r\nContent-Length: 0\r\n\r\n",
            accepted(WireMessage("1 200", listOf("x: \u00a0v\u00a0", "content-length: 0"), "")),
        ),
        row(
            "an empty value is a value",
            s(27),
            "${GET}X:\r\n\r\n",
            accepted(WireMessage("GET / 1", listOf("host: a", "x: "), "")),
            "${OK}X:\r\nContent-Length: 0\r\n\r\n",
            accepted(WireMessage("1 200", listOf("x: ", "content-length: 0"), "")),
        ),
        // ── the request line and the status line: RFC 9112 section 3, 4 ───────────────────────────────────────────
        row(
            "version with a suffix",
            s(5, 15),
            "GET / HTTP/1.1x\r\nHost: a\r\n\r\n",
            refused,
            "HTTP/1.1x 200 OK\r\nContent-Length: 0\r\n\r\n",
            refused,
        ),
        row(
            "version with two minor digits",
            s(5, 24),
            "GET / HTTP/1.11\r\nHost: a\r\n\r\n",
            refused,
            "HTTP/1.11 200 OK\r\nContent-Length: 0\r\n\r\n",
            refused,
        ),
        row(
            "version with a wrapping major",
            s(24),
            "GET / HTTP/257.1\r\nHost: a\r\n\r\n",
            refused,
            "HTTP/257.1 200 OK\r\nContent-Length: 0\r\n\r\n",
            refused,
        ),
        row(
            "not a version",
            s(15, 40),
            "GET / FOO/1.1\r\nHost: a\r\n\r\n",
            refused,
            "FOO/1.1 200 OK\r\nContent-Length: 0\r\n\r\n",
            refused,
        ),
        row("method with a suffix of other octets", s(6, 40), "GE@T / HTTP/1.1\r\nHost: a\r\n\r\n", refused),
        row("method with a control octet", s(6), "GE\u0001T / HTTP/1.1\r\nHost: a\r\n\r\n", refused),
        row("LF between the method and the target", s(9), "GET\n/ HTTP/1.1\r\nHost: a\r\n\r\n", refused),
        row("tab between the method and the target", s(9), "GET\t/ HTTP/1.1\r\nHost: a\r\n\r\n", refused),
        row("target with a space", s(7), "GET /a b HTTP/1.1\r\nHost: a\r\n\r\n", refused),
        row("target with a control octet", s(7), "GET /\u0001 HTTP/1.1\r\nHost: a\r\n\r\n", refused),
        row("target with an octet above 127", s(7), "GET /\u00e9 HTTP/1.1\r\nHost: a\r\n\r\n", refused),
        row("target with a backslash", s(7), "GET /a\\b HTTP/1.1\r\nHost: a\r\n\r\n", refused),
        row("target with a bad percent", s(7), "GET /%zz HTTP/1.1\r\nHost: a\r\n\r\n", refused),
        row("asterisk target on GET", s(7), "GET * HTTP/1.1\r\nHost: a\r\n\r\n", refused),
        row(
            "asterisk target on OPTIONS",
            emptyList(),
            "OPTIONS * HTTP/1.1\r\nHost: a\r\n\r\n",
            accepted(WireMessage("OPTIONS * 1", listOf("host: a"), "")),
        ),
        row("CONNECT with a path", s(7), "CONNECT /x HTTP/1.1\r\nHost: a\r\n\r\n", refused),
        // RFC 9110 section 4.2.4: a recipient SHOULD treat user information in an http URI from an untrusted source as an error.
        row("absolute target with user information", s(7), "GET http://u@a/ HTTP/1.1\r\nHost: a\r\n\r\n", refused),
        // The host rules are one set wherever a host is read (:address): in a Host field, in an authority-form target and in an absolute-form
        // one, whose authority is the request's (RFC 9112 section 3.2.2).
        row(
            "absolute target with a plain host",
            emptyList(),
            "GET http://a:80/x HTTP/1.1\r\nHost: a\r\n\r\n",
            accepted(WireMessage("GET http://a:80/x 1", listOf("host: a"), "")),
        ),
        row(
            "absolute target with an at sign behind its authority",
            emptyList(),
            "GET http://a?x=@b HTTP/1.1\r\nHost: a\r\n\r\n",
            accepted(WireMessage("GET http://a?x=@b 1", listOf("host: a"), "")),
        ),
        row("absolute target with a hex host", emptyList(), "GET http://0x7f.0.0.1/ HTTP/1.1\r\nHost: a\r\n\r\n", refused),
        row("absolute target with no host", emptyList(), "GET http:///x HTTP/1.1\r\nHost: a\r\n\r\n", refused),
        row("absolute target with an open bracket", emptyList(), "GET http://[::1 HTTP/1.1\r\nHost: a\r\n\r\n", refused),
        row("absolute target with a port too large", emptyList(), "GET http://a:65536/ HTTP/1.1\r\nHost: a\r\n\r\n", refused),
        row("Host field with a port too large", emptyList(), "GET / HTTP/1.1\r\nHost: a:65536\r\n\r\n", refused),
        row("Host field with an empty label", emptyList(), "GET / HTTP/1.1\r\nHost: a..b\r\n\r\n", refused),
        row("Host field with a sub-delimiter", emptyList(), "GET / HTTP/1.1\r\nHost: a=b\r\n\r\n", refused),
        row("Host field with a bracketed name", emptyList(), "GET / HTTP/1.1\r\nHost: [zz]\r\n\r\n", refused),
        row("CONNECT to a hex host", emptyList(), "CONNECT 0x7f.0.0.1:80 HTTP/1.1\r\nHost: a\r\n\r\n", refused),
        row("CONNECT to a host with user information", emptyList(), "CONNECT u@a:80 HTTP/1.1\r\nHost: a\r\n\r\n", refused),
        row("Host field with a hex last label", emptyList(), "GET / HTTP/1.1\r\nHost: 0x7f.0.0.1\r\n\r\n", refused),
        row("Host field with a hex number", emptyList(), "GET / HTTP/1.1\r\nHost: 0x7f000001\r\n\r\n", refused),
        row("Host field with a leading zero octet", emptyList(), "GET / HTTP/1.1\r\nHost: 010.0.0.1\r\n\r\n", refused),
        row("Host field with a short IPv4 form", emptyList(), "GET / HTTP/1.1\r\nHost: 127.1\r\n\r\n", refused),
        row(
            "Host field with a mapped IPv4 tail with a leading zero",
            emptyList(),
            "GET / HTTP/1.1\r\nHost: [::ffff:010.0.0.1]\r\n\r\n",
            refused,
        ),
        row("Host field with a zone", emptyList(), "GET / HTTP/1.1\r\nHost: [fe80::1%25eth0]\r\n\r\n", refused),
        row("Host field with two trailing dots", emptyList(), "GET / HTTP/1.1\r\nHost: a..\r\n\r\n", refused),
        row(
            "Host field with one trailing dot",
            emptyList(),
            "GET / HTTP/1.1\r\nHost: a.\r\n\r\n",
            accepted(WireMessage("GET / 1", listOf("host: a."), "")),
        ),
        row(
            "Host field with a dotted decimal address",
            emptyList(),
            "GET / HTTP/1.1\r\nHost: 127.0.0.1:8080\r\n\r\n",
            accepted(WireMessage("GET / 1", listOf("host: 127.0.0.1:8080"), "")),
        ),
        row("absolute target with a backslash", s(7), "GET http://a\\b/ HTTP/1.1\r\nHost: a\r\n\r\n", refused),
        // ── many messages in one stream: RFC 9112 section 9.3 ─────────────────────────────────────────────────────
        row(
            "a request after a zero length",
            s(48),
            "${POST}Content-Length: 0\r\n\r\n$GET\r\n",
            accepted(WireMessage("POST / 1", listOf("host: a", "content-length: 0"), ""), getMessage),
        ),
        row(
            "a request after a chunked body",
            s(48),
            "${CHUNKED_POST}1\r\nA\r\n0\r\n\r\n$GET\r\n",
            accepted(WireMessage("POST / 1", listOf("host: a", "transfer-encoding: chunked"), "A"), getMessage),
        ),
        row("three requests", s(48), "$GET\r\n$GET\r\n$GET\r\n", accepted(getMessage, getMessage, getMessage)),
        row("a bad request after a good one", s(45), "$GET\r\nGET / HTTP/1.1\r\nHost: a\r\nX : y\r\n\r\n", refusedAfter(getMessage)),
        row("one byte after a chunked request", emptyList(), "${CHUNKED_POST}0\r\n\r\nX", accepted(chunkedPost)),
    )

/** The Garden's findings against our server (the bytes as a request) or our client (the bytes as the answer to one GET). */
internal abstract class GardenTable(
    name: String,
    private val server: Boolean,
) : ConformanceTable<WireTrace>(name) {
    override val workBudget get() = WorkBudget(base = 20, perByte = 8)

    internal val rows: List<GardenRow> = gardenRows.filter { if (server) it.server != null else it.client != null }

    override val cases: List<Case<WireTrace>> =
        rows.map { r ->
            Case(r.id, script { peer(wire((if (server) r.request else r.response)!!)) }, (if (server) r.server else r.client)!!)
        }

    abstract fun run(steps: List<Step>): WireTrace

    override fun observe(
        case: Case<WireTrace>,
        steps: List<Step>,
    ): WireTrace = run(steps)
}

internal class GardenServerTableTest : GardenTable("garden-server", server = true) {
    override fun run(steps: List<Step>): WireTrace = serverTrace(steps)
}

internal class GardenClientTableTest : GardenTable("garden-client", server = false) {
    override fun run(steps: List<Step>): WireTrace = clientTrace(steps)
}

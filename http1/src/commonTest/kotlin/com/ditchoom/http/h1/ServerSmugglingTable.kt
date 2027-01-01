package com.ditchoom.http.h1

import com.ditchoom.buffer.bytes
import com.ditchoom.http.HeadLimits
import com.ditchoom.http.HttpLimit
import com.ditchoom.http.h1.testkit.wire
import com.ditchoom.http.server.HttpServerOptions
import com.ditchoom.http.server.ServerLimits
import com.ditchoom.sansio.testkit.conformance.Case
import com.ditchoom.sansio.testkit.conformance.CaseId
import com.ditchoom.sansio.testkit.conformance.ConformanceTable
import com.ditchoom.sansio.testkit.conformance.Step
import com.ditchoom.sansio.testkit.conformance.WorkBudget
import com.ditchoom.sansio.testkit.conformance.script
import kotlin.test.Test
import kotlin.test.assertTrue

/** How the server ended a refused request: the status it answered and the rule (or bound) the connection ended with, and how many requests it handed up first. */
internal data class ServerRefusal(
    val status: String,
    val verdict: String,
    val seen: Int,
)

/**
 * Request smuggling and desync vectors against the server connection, as one table: each row is refused with the status RFC 9112
 * / RFC 9110 names for it, `connection: close`, our finish, and the typed verdict, the same at every split of the bytes; no
 * request after the refused bytes reaches the handler, and no refused request is answered. The parser-level rules behind them are
 * [SmugglingTable]'s.
 */
internal class ServerSmugglingTable : ConformanceTable<ServerRefusal>("h1-server-smuggling") {
    override val workBudget get() = WorkBudget(base = 39, perByte = 7)

    private class Row(
        val name: String,
        val bytes: String,
        val status: String,
        val verdict: String,
        /** Requests the handler sees before the refusal (a refusal inside content follows its own head). */
        val seen: Int = 0,
        val options: HttpServerOptions = HttpServerOptions.Default,
        /** How the handler answers: at once with 200, or (for a refusal inside content) not before the content. */
        val answer: (H1Server, ReceivedRequest, H1Exchange) -> Unit = answerWith("ok"),
    )

    private val unanswered: (H1Server, ReceivedRequest, H1Exchange) -> Unit = { _, _, _ -> }

    private val head = "POST / HTTP/1.1\r\nHost: h\r\n"
    private val get = "GET / HTTP/1.1\r\nHost: h\r\n\r\n"
    private val small =
        HttpServerOptions.Default.withLimits(
            ServerLimits.Default.withHead(HeadLimits.Default.withMaxHeadBytes(64.bytes).withMaxFields(4)),
        )
    private val bad = "400 Bad Request"

    private val rows =
        listOf(
            // ── framing: RFC 9112 §6.1, §6.3 ──────────────────────────────────────────────────────────────────────
            Row(
                "CL.TE",
                "${head}Content-Length: 6\r\nTransfer-Encoding: chunked\r\n\r\n0\r\n\r\nX",
                bad,
                "ContentLengthWithTransferEncoding",
            ),
            Row(
                "TE.CL",
                "${head}Transfer-Encoding: chunked\r\nContent-Length: 3\r\n\r\n8\r\nSMUGGLED\r\n0\r\n\r\n",
                bad,
                "ContentLengthWithTransferEncoding",
            ),
            Row("CL.CL different", "${head}Content-Length: 4\r\nContent-Length: 6\r\n\r\nabcdef", bad, "InvalidContentLength"),
            Row(
                "CONNECT with CL",
                "CONNECT h:443 HTTP/1.1\r\nhost: h:443\r\nContent-Length: 10\r\n\r\nblarfcicle",
                bad,
                "ContentOnConnect",
            ),
            Row("CONNECT with CL 0", "CONNECT h:443 HTTP/1.1\r\nhost: h:443\r\nContent-Length: 0\r\n\r\n", bad, "ContentOnConnect"),
            Row(
                "CONNECT with TE",
                "CONNECT h:443 HTTP/1.1\r\nhost: h:443\r\nTransfer-Encoding: chunked\r\n\r\n0\r\n\r\n",
                bad,
                "ContentOnConnect",
            ),
            Row("CL list", "${head}Content-Length: 4, 6\r\n\r\n", bad, "InvalidContentLength"),
            Row("CL signed", "${head}Content-Length: +4\r\n\r\n", bad, "InvalidContentLength"),
            Row("CL hex", "${head}Content-Length: 0x4\r\n\r\n", bad, "InvalidContentLength"),
            Row("CL overflow", "${head}Content-Length: 99999999999999999999\r\n\r\n", bad, "InvalidContentLength"),
            Row("CL empty", "${head}Content-Length:\r\n\r\n", bad, "InvalidContentLength"),
            Row("TE xchunked", "${head}Transfer-Encoding: xchunked\r\n\r\n", bad, "ChunkedNotFinal"),
            Row("TE chunked not final", "${head}Transfer-Encoding: chunked, identity\r\n\r\n", bad, "ChunkedNotFinal"),
            Row("TE chunked then line", "${head}Transfer-Encoding: chunked\r\nTransfer-Encoding: x\r\n\r\n", bad, "ChunkedNotFinal"),
            Row("TE chunked twice", "${head}Transfer-Encoding: chunked, chunked\r\n\r\n", bad, "ChunkedTwice"),
            Row("TE quoted", "${head}Transfer-Encoding: \"chunked\"\r\n\r\n", bad, "InvalidTransferEncoding"),
            Row("TE parameter", "${head}Transfer-Encoding: chunked;x=1\r\n\r\n", bad, "InvalidTransferEncoding"),
            Row("TE gzip, chunked", "${head}Transfer-Encoding: gzip, chunked\r\n\r\n", "501 Not Implemented", "UnsupportedTransferCoding"),
            Row("TE in HTTP/1.0", "POST / HTTP/1.0\r\nTransfer-Encoding: chunked\r\n\r\n", bad, "TransferEncodingInHttp10"),
            // ── field syntax: §5, RFC 9110 §5.5 ───────────────────────────────────────────────────────────────────
            Row("space before colon", "${head}Transfer-Encoding : chunked\r\n\r\n", bad, "WhitespaceBeforeColon"),
            Row("tab before colon", "${head}Content-Length\t: 5\r\n\r\n", bad, "WhitespaceBeforeColon"),
            Row("obs-fold", "${head}X: a\r\n Transfer-Encoding: chunked\r\n\r\n", bad, "ObsFold"),
            Row(
                "fold into first field",
                "POST / HTTP/1.1\r\n Transfer-Encoding: chunked\r\nHost: h\r\n\r\n",
                bad,
                "WhitespaceBeforeFirstField",
            ),
            Row("bare LF in field", "${head}X: X\nTransfer-Encoding: chunked\r\n\r\n", bad, "BareLf"),
            Row("bare LF ends head", "$head\n", bad, "BareLf"),
            Row("bare LF request line", "GET / HTTP/1.1\nHost: h\r\n\r\n", bad, "BareLf"),
            Row("bare CR in value", "${head}X: a\rTransfer-Encoding: chunked\r\n\r\n", bad, "BareCr"),
            Row("NUL in value", "${head}X: a\u0000b\r\n\r\n", bad, "InvalidFieldValue"),
            Row("name without colon", "${head}Transfer-Encoding chunked\r\n\r\n", bad, "InvalidFieldName"),
            // ── Host and the request line: §3 ─────────────────────────────────────────────────────────────────────
            Row("missing Host", "GET / HTTP/1.1\r\n\r\n", bad, "MissingHost"),
            Row("two Hosts", "GET / HTTP/1.1\r\nHost: a\r\nHost: b\r\n\r\n", bad, "DuplicateHost"),
            Row("Host with userinfo", "GET / HTTP/1.1\r\nHost: user@h\r\n\r\n", bad, "InvalidHost"),
            Row("two spaces", "GET  / HTTP/1.1\r\nHost: h\r\n\r\n", bad, "InvalidRequestLine"),
            Row("fragment in target", "GET /a#b HTTP/1.1\r\nHost: h\r\n\r\n", bad, "InvalidTarget"),
            Row("HTTP/0.9 line", "GET /\r\n\r\n", bad, "InvalidRequestLine"),
            Row("HTTP/2 line", "GET / HTTP/2.0\r\nHost: h\r\n\r\n", "505 HTTP Version Not Supported", "UnsupportedVersion"),
            Row("HTTP/2 preface", "PRI * HTTP/2.0\r\n\r\nSM\r\n\r\n", "505 HTTP Version Not Supported", "UnsupportedVersion"),
            // ── chunked content: §7.1 (the head was read: its request is handed up, then answered with the status) ─
            Row(
                "chunk size not hex",
                "${head}Transfer-Encoding: chunked\r\n\r\nz\r\n",
                bad,
                "InvalidChunkSize",
                seen = 1,
                answer = unanswered,
            ),
            Row(
                "chunk size overflow",
                "${head}Transfer-Encoding: chunked\r\n\r\n10000000000000000\r\n",
                bad,
                "InvalidChunkSize",
                seen = 1,
                answer = unanswered,
            ),
            Row(
                "chunk size signed",
                "${head}Transfer-Encoding: chunked\r\n\r\n-1\r\n",
                bad,
                "InvalidChunkSize",
                seen = 1,
                answer = unanswered,
            ),
            Row(
                "chunk data overrun",
                "${head}Transfer-Encoding: chunked\r\n\r\n2\r\nabc\r\n0\r\n\r\n",
                bad,
                "MissingChunkDataEnd",
                seen = 1,
                answer = unanswered,
            ),
            Row(
                "chunk ext bare",
                "${head}Transfer-Encoding: chunked\r\n\r\n1;\r\na\r\n0\r\n\r\n",
                bad,
                "InvalidChunkExtension",
                seen = 1,
                answer = unanswered,
            ),
            Row(
                "chunk line too long",
                "${head}Transfer-Encoding: chunked\r\n\r\n1;" + "a".repeat(ChunkedDecoder.MAX_CHUNK_LINE) + "\r\n",
                "413 Content Too Large",
                "Overrun(which=${HttpLimit.ChunkLineBytes}",
                seen = 1,
                answer = unanswered,
            ),
            // ── bounds: RFC 9110 §15.5.15, §15.5.20 ───────────────────────────────────────────────────────────────
            Row(
                "head too large",
                "GET / HTTP/1.1\r\nHost: h\r\nX: " + "a".repeat(80) + "\r\n\r\n",
                "431 Request Header Fields Too Large",
                "Overrun(which=${HttpLimit.HeadBytes}",
                options = small,
            ),
            Row(
                "too many fields",
                "GET / HTTP/1.1\r\nHost: h\r\nA: 1\r\nB: 2\r\nC: 3\r\nD: 4\r\n\r\n",
                "431 Request Header Fields Too Large",
                "Overrun(which=${HttpLimit.FieldCount}",
                options = small,
            ),
            Row(
                "request line too long",
                "GET /" + "a".repeat(80) + " HTTP/1.1\r\nHost: h\r\n\r\n",
                "414 URI Too Long",
                "Overrun(which=${HttpLimit.RequestLineBytes}",
                options = small,
            ),
            // ── a good request, then smuggled bytes: the good one is answered first, in order ───────────────────────
            Row(
                "good then CL.TE",
                get + "${head}Content-Length: 6\r\nTransfer-Encoding: chunked\r\n\r\n0\r\n\r\nX",
                bad,
                "ContentLengthWithTransferEncoding",
                seen = 1,
            ),
            Row("good then bare LF", get + "GET /x HTTP/1.1\nHost: h\r\n\r\n", bad, "BareLf", seen = 1),
        )

    private val byId: Map<CaseId, Row> = rows.associateBy { CaseId.Rfc(9112, "server-smuggling", it.name) }

    override val cases: List<Case<ServerRefusal>> =
        rows.map {
            Case(
                CaseId.Rfc(9112, "server-smuggling", it.name),
                script { peer(wire(it.bytes)) },
                ServerRefusal(it.status, it.verdict, it.seen),
            )
        }

    override fun observe(
        case: Case<ServerRefusal>,
        steps: List<Step>,
    ): ServerRefusal {
        val row = byId.getValue(case.id)
        val text = textOf(steps)
        val out = runServerCase(text, cutsOf(steps), answer = row.answer, options = row.options)
        val written = out.substringAfter("written: ").substringBefore("\nlog: ")
        val refusal = "HTTP/1.1 ${row.status}\r\ncontent-length: 0\r\nconnection: close\r\n\r\n|Finished|"
        val status =
            if (written.endsWith(refusal)) {
                row.status
            } else {
                "no refusal with ${row.status} at the end of: $written"
            }
        val seen = Regex("request \\d+ ").findAll(out.substringAfter("\nlog: ")).count()
        val answered = Regex("HTTP/1.1 200 OK").findAll(written).count()
        check(answered <= row.seen) { "${row.name}: a refused request was answered\n$out" }
        val end = out.substringAfterLast("end(").substringBefore(");")
        return ServerRefusal(status, if (end.contains(row.verdict)) row.verdict else end, seen)
    }
}

/** The one refusal that needs its own reading: inside a request's content, after its head was handed up and not answered. */
class ServerSmugglingTest {
    private val head = "POST / HTTP/1.1\r\nHost: h\r\n"
    private val unanswered: (H1Server, ReceivedRequest, H1Exchange) -> Unit = { _, _, _ -> }

    @Test
    fun aRefusalInsideARequestsContentAnswersThatRequestWhenItWasNotAnswered() {
        val bytes = "${head}Transfer-Encoding: chunked\r\n\r\nz\r\n"
        val out = runServerCase(bytes, intArrayOf(bytes.length), answer = unanswered)
        assertTrue(out.contains("written: HTTP/1.1 400 Bad Request\r\ncontent-length: 0\r\nconnection: close\r\n\r\n"), out)
        assertTrue(out.contains("content 0 Failure/End/Broke/Violated/Http1/Chunk/InvalidChunkSize"), out)
        assertTrue(out.contains("exchanges: exchange 0 Failure/End/Broke/Violated/Http1/Chunk/InvalidChunkSize"), out)
    }
}

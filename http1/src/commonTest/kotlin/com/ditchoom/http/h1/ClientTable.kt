package com.ditchoom.http.h1

import com.ditchoom.buffer.bytes
import com.ditchoom.http.HeadLimits
import com.ditchoom.http.HttpVersion
import com.ditchoom.http.Method
import com.ditchoom.http.h1.testkit.requestHead
import com.ditchoom.http.h1.testkit.wire
import com.ditchoom.sansio.testkit.conformance.Case
import com.ditchoom.sansio.testkit.conformance.CaseId
import com.ditchoom.sansio.testkit.conformance.ConformanceTable
import com.ditchoom.sansio.testkit.conformance.Step
import com.ditchoom.sansio.testkit.conformance.WorkBudget
import com.ditchoom.sansio.testkit.conformance.script

/**
 * What a client did with one exchange, as its events reported it: the bytes it wrote, the heads and the content it handed up
 * (the content as text, one entry per message), how the exchange ended, how the connection ended, and whether the machine above
 * a switch was opened.
 */
internal data class ClientFacts(
    val written: String,
    val heads: List<String>,
    val content: List<String>,
    val exchange: String,
    val connection: String,
    val opened: Boolean = false,
)

private fun unhex(hex: String): String =
    buildString {
        for (i in 0 until hex.length step 2) append(hex.substring(i, i + 2).toInt(16).toChar())
    }

/** A bound's own numbers are not the exchange's rule: the limit that was passed is named by the failure's type. */
private fun rule(text: String): String = if (text.contains("Overrun(")) text.substringBefore("Overrun(") + "Overrun" else text

internal fun factsOf(
    written: String,
    transcript: String,
): ClientFacts =
    ClientFacts(
        written = written,
        heads = Regex("head [^;]*").findAll(transcript).map { it.value }.toList(),
        content = Regex("message\\(([0-9a-f]*)\\)").findAll(transcript).map { unhex(it.groupValues[1]) }.toList(),
        exchange = rule(transcript.substringAfter("exchange ").substringBefore(";")),
        connection = rule(transcript.substringAfterLast("end(").removeSuffix(");")),
        opened = transcript.contains("above opened"),
    )

/** The exchanges RFC 9110 and RFC 9112 give as examples or rules, each checked at every split of its response. */
internal class ClientTable : ConformanceTable<ClientFacts>("h1-client") {
    override val workBudget get() = WorkBudget(base = 14, perByte = 7)

    internal class Row(
        val section: String,
        val rule: String,
        val case: ClientCase,
        val expected: ClientFacts,
    )

    private fun get(
        target: String,
        vararg fields: Pair<String, String>,
    ) = requestHead(Method.Get, target, *fields)

    private val hello = "Hello World! My content includes a trailing CRLF.\r\n"
    private val small = H1Settings.Default.withHeadLimits(HeadLimits.Default.withMaxHeadBytes(64.bytes).withMaxFields(4))

    internal val rows =
        listOf(
            Row(
                "9110 3.9",
                "the Hello exchange",
                ClientCase(
                    "RFC 9110 3.9",
                    get("/hello.txt", "User-Agent" to "curl/7.64.1", "Host" to "www.example.com", "Accept-Language" to "en, mi"),
                    "HTTP/1.1 200 OK\r\nDate: Mon, 27 Jul 2009 12:28:53 GMT\r\nServer: Apache\r\n" +
                        "Last-Modified: Wed, 22 Jul 2009 19:15:56 GMT\r\nETag: \"34aa387-d-1568eb00\"\r\nAccept-Ranges: bytes\r\n" +
                        "Content-Length: 51\r\nVary: Accept-Encoding\r\nContent-Type: text/plain\r\n\r\n$hello",
                ),
                ClientFacts(
                    "GET /hello.txt HTTP/1.1\r\nuser-agent: curl/7.64.1\r\nhost: www.example.com\r\naccept-language: en, mi\r\n\r\n",
                    listOf(
                        "head 200 [date=Mon, 27 Jul 2009 12:28:53 GMT][server=Apache][last-modified=Wed, 22 Jul 2009 19:15:56 GMT][etag=\"34aa387-d-1568eb00\"][accept-ranges=bytes][content-length=51][vary=Accept-Encoding][content-type=text/plain] Framing.length(51)",
                    ),
                    listOf("Hello World! My content includes a trailing CRLF.\r\n"),
                    "PeerFinished Failure/End/ByPeer/PeerFinished trailers=",
                    "Failure/End/ByPeer/PeerFinished",
                    false,
                ),
            ),
            Row(
                "9112 7.1",
                "chunked with trailers",
                ClientCase(
                    "RFC 9112 7.1",
                    get("/", "Host" to "h", "TE" to "trailers"),
                    "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\nTrailer: Expires\r\n\r\n" +
                        "4\r\nWiki\r\n5;name=value\r\npedia\r\nE;q=\"a b\"\r\n in\r\n\r\nchunks.\r\n0\r\nExpires: Wed, 21 Oct 2015 07:28:00 GMT\r\n\r\n",
                ),
                ClientFacts(
                    "GET / HTTP/1.1\r\nhost: h\r\nte: trailers\r\n\r\n",
                    listOf("head 200 [transfer-encoding=chunked][trailer=Expires] Framing.Chunked"),
                    listOf("Wikipedia in\r\n\r\nchunks."),
                    "PeerFinished Failure/End/ByPeer/PeerFinished trailers=[expires=Wed, 21 Oct 2015 07:28:00 GMT]",
                    "Failure/End/ByPeer/PeerFinished",
                    false,
                ),
            ),
            Row(
                "9112 6.3",
                "rule 1: HEAD has no content whatever the fields say",
                ClientCase("rule 1 Head", requestHead(Method.Head, "/", "Host" to "h"), "HTTP/1.1 200 OK\r\nContent-Length: 51\r\n\r\n"),
                ClientFacts(
                    "HEAD / HTTP/1.1\r\nhost: h\r\n\r\n",
                    listOf("head 200 [content-length=51] Framing.None"),
                    listOf(""),
                    "PeerFinished Failure/End/ByPeer/PeerFinished trailers=",
                    "Failure/End/ByPeer/PeerFinished",
                    false,
                ),
            ),
            Row(
                "9112 6.3",
                "rule 1: 1xx and 204 have no content",
                ClientCase(
                    "rule 1 1xx 204",
                    requestHead(Method.Get, "/", "Host" to "h"),
                    "HTTP/1.1 100 Continue\r\n\r\nHTTP/1.1 102 Processing\r\n\r\nHTTP/1.1 103 Early Hints\r\nLink: </a>\r\n\r\nHTTP/1.1 204 No Content\r\n\r\n",
                ),
                ClientFacts(
                    "GET / HTTP/1.1\r\nhost: h\r\n\r\n",
                    listOf(
                        "head 100  Framing.None",
                        "head 102  Framing.None",
                        "head 103 [link=</a>] Framing.None",
                        "head 204  Framing.None",
                    ),
                    listOf(""),
                    "PeerFinished Failure/End/ByPeer/PeerFinished trailers=",
                    "Failure/End/ByPeer/PeerFinished",
                    false,
                ),
            ),
            Row(
                "9112 6.3",
                "rule 1: 304 has no content whatever the fields say",
                ClientCase(
                    "rule 1 304",
                    requestHead(Method.Get, "/", "Host" to "h"),
                    "HTTP/1.1 304 Not Modified\r\nETag: \"x\"\r\nContent-Length: 9\r\n\r\n",
                ),
                ClientFacts(
                    "GET / HTTP/1.1\r\nhost: h\r\n\r\n",
                    listOf("head 304 [etag=\"x\"][content-length=9] Framing.None"),
                    listOf(""),
                    "PeerFinished Failure/End/ByPeer/PeerFinished trailers=",
                    "Failure/End/ByPeer/PeerFinished",
                    false,
                ),
            ),
            Row(
                "9112 6.3",
                "rule 2: CONNECT switches on 2xx",
                ClientCase(
                    "RFC 9112 3.2.3",
                    requestHead(Method.Connect, "www.example.com:80", "Host" to "www.example.com"),
                    "HTTP/1.1 200 OK\r\n\r\ntunnel",
                    upgrade = true,
                ),
                ClientFacts(
                    "CONNECT www.example.com:80 HTTP/1.1\r\nhost: www.example.com\r\n\r\n",
                    listOf("head 200  Framing.Switched"),
                    listOf("", "tunnel"),
                    "PeerFinished Failure/End/ByPeer/PeerFinished trailers=",
                    "Failure/End/ByPeer/PeerFinished",
                    true,
                ),
            ),
            Row(
                "9112 6.3",
                "rule 8: an HTTP/1.0 response without a length ends at close",
                ClientCase("rule 8", get("/", "Host" to "h"), "HTTP/1.0 200 OK\r\nContent-Type: text/plain\r\n\r\nto the end"),
                ClientFacts(
                    "GET / HTTP/1.1\r\nhost: h\r\n\r\n",
                    listOf("head 200 [content-type=text/plain] Framing.UntilClose"),
                    listOf("to the end"),
                    "PeerFinished Failure/End/ByPeer/PeerFinished trailers=",
                    "Failure/End/ByPeer/PeerFinished",
                    false,
                ),
            ),
            Row(
                "9112 9.3",
                "persistence: 1.0 keep-alive",
                ClientCase(
                    "1.0 keep-alive",
                    get("/", "Host" to "h"),
                    "HTTP/1.0 200 OK\r\nConnection: keep-alive\r\nContent-Length: 1\r\n\r\nx",
                ),
                ClientFacts(
                    "GET / HTTP/1.1\r\nhost: h\r\n\r\n",
                    listOf("head 200 [connection=keep-alive][content-length=1] Framing.length(1)"),
                    listOf("x"),
                    "PeerFinished Failure/End/ByPeer/PeerFinished trailers=",
                    "Failure/End/ByPeer/PeerFinished",
                    false,
                ),
            ),
            Row(
                "9112 9.3",
                "persistence: close",
                ClientCase("close", get("/", "Host" to "h"), "HTTP/1.1 200 OK\r\nConnection: close\r\nContent-Length: 1\r\n\r\nx"),
                ClientFacts(
                    "GET / HTTP/1.1\r\nhost: h\r\n\r\n",
                    listOf("head 200 [connection=close][content-length=1] Framing.length(1)"),
                    listOf("x"),
                    "PeerFinished Failure/End/ByPeer/PeerFinished trailers=",
                    "Failure/End/ByPeer/PeerFinished",
                    false,
                ),
            ),
            Row(
                "9110 8.6",
                "equal Content-Lengths read as one",
                ClientCase("42, 42", get("/", "Host" to "h"), "HTTP/1.1 200 OK\r\nContent-Length: 2, 2\r\nContent-Length: 2\r\n\r\nok"),
                ClientFacts(
                    "GET / HTTP/1.1\r\nhost: h\r\n\r\n",
                    listOf("head 200 [content-length=2, 2][content-length=2] Framing.length(2)"),
                    listOf("ok"),
                    "PeerFinished Failure/End/ByPeer/PeerFinished trailers=",
                    "Failure/End/ByPeer/PeerFinished",
                    false,
                ),
            ),
            Row(
                "9110 10.1.1",
                "a final answer before Continue keeps the content",
                ClientCase(
                    "100-continue refused",
                    requestHead(Method.Put, "/up", "Host" to "h", "Content-Length" to "4", "Expect" to "100-continue"),
                    "HTTP/1.1 417 Expectation Failed\r\nContent-Length: 0\r\n\r\n",
                    content = listOf("da", "ta"),
                ),
                ClientFacts(
                    "PUT /up HTTP/1.1\r\nhost: h\r\ncontent-length: 4\r\nexpect: 100-continue\r\n\r\n",
                    listOf("head 417 [content-length=0] Framing.length(0)"),
                    listOf(""),
                    "PeerFinished Failure/End/ByPeer/PeerFinished trailers=",
                    "Failure/End/ByPeer/PeerFinished",
                    false,
                ),
            ),
            Row(
                "9112 3",
                "an HTTP/1.0 request is written as one",
                ClientCase(
                    "1.0",
                    requestHead(Method.Get, "/", version = HttpVersion.Http10),
                    "HTTP/1.0 200 OK\r\nContent-Length: 0\r\n\r\n",
                ),
                ClientFacts(
                    "GET / HTTP/1.0\r\n\r\n",
                    listOf("head 200 [content-length=0] Framing.length(0)"),
                    listOf(""),
                    "PeerFinished Failure/End/ByPeer/PeerFinished trailers=",
                    "Failure/End/ByPeer/PeerFinished",
                    false,
                ),
            ),
            Row(
                "9112 2.3",
                "a head over its byte bound is refused",
                ClientCase("head bytes", get("/", "Host" to "h"), "HTTP/1.1 200 OK\r\nX: " + "a".repeat(80) + "\r\n\r\n", settings = small),
                ClientFacts(
                    "GET / HTTP/1.1\r\nhost: h\r\n\r\n",
                    listOf(),
                    listOf(""),
                    "Overrun Failure/End/Broke/Overrun",
                    "Failure/End/Broke/Overrun",
                    false,
                ),
            ),
            Row(
                "9112 2.3",
                "a head over its field-count bound is refused",
                ClientCase(
                    "field count",
                    get("/", "Host" to "h"),
                    "HTTP/1.1 200 OK\r\nA: 1\r\nB: 1\r\nC: 1\r\nD: 1\r\nE: 1\r\n\r\n",
                    settings = small,
                ),
                ClientFacts(
                    "GET / HTTP/1.1\r\nhost: h\r\n\r\n",
                    listOf(),
                    listOf(""),
                    "Overrun Failure/End/Broke/Overrun",
                    "Failure/End/Broke/Overrun",
                    false,
                ),
            ),
        )

    private val byId: Map<CaseId, Row> = rows.associateBy { CaseId.Rfc(9112, it.section, it.rule) }

    override val cases: List<Case<ClientFacts>> =
        rows.map { Case(CaseId.Rfc(9112, it.section, it.rule), script { peer(wire(it.case.response)) }, it.expected) }

    override fun observe(
        case: Case<ClientFacts>,
        steps: List<Step>,
    ): ClientFacts {
        val row = byId.getValue(case.id)
        val (written, transcript) =
            runCaseParts(
                ClientCase(row.case.name, row.case.request, textOf(steps), row.case.content, row.case.settings, row.case.upgrade),
                cutsOf(steps),
            )
        return factsOf(written, transcript)
    }
}

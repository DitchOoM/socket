package com.ditchoom.http.h1

import com.ditchoom.http.RequestContent
import com.ditchoom.http.HeadLimits
import com.ditchoom.http.HttpVersion
import com.ditchoom.http.Method
import com.ditchoom.http.RequestHead
import com.ditchoom.sansio.End
import com.ditchoom.sansio.Fields
import com.ditchoom.sansio.PeerReason
import com.ditchoom.sansio.testkit.EventLog
import com.ditchoom.sansio.testkit.MachineHarness
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** One exchange: the request, its content pieces, the response bytes as they arrive, and the settings. */
class Case(
    val name: String,
    val request: RequestHead,
    val response: String,
    val content: List<String> = emptyList(),
    val settings: H1Settings = H1Settings.Default,
    val upgrade: Boolean = false,
)

/**
 * Runs [case] with its response cut at [cuts] (piece ends, ascending; the last is the size), then the peer finishing.
 * Answers everything observable: the bytes written, every event, the exchange's end and the connection's verdict.
 */
fun runCase(
    case: Case,
    cuts: IntArray,
): String {
    val log = EventLog()
    val client = H1Client(case.settings)
    val content = if (case.content.isEmpty()) RequestContent.None else ScriptedContent(case.content)
    val events = LoggedResponse(log)
    if (case.upgrade) client.upgrade(case.request, content, events, RecordingMachine(log)) else client.send(case.request, content, events)
    val h = MachineHarness(LoggedClient(client, log))
    h.room(Int.MAX_VALUE)
    val bytes = wire(case.response)
    var from = 0
    for (to in cuts) {
        if (h.isEnded || h.hasRefused) break
        val piece = bytes.slice()
        piece.setLimit(to)
        piece.position(from)
        h.feed(piece)
        from = to
    }
    val written = h.written()
    if (!h.isEnded) h.flush()
    if (!h.isEnded && !h.hasRefused) h.finish()
    if (!h.isEnded) h.end(End.ByPeer.Finished(Unit, PeerReason.None, Fields.Empty))
    h.assertNothingKept()
    return "written: $written\n${log.transcript()}"
}

/** [case] fed whole, cut at every offset, and one byte at a time must give one and the same outcome. */
fun assertSameAtEverySplit(case: Case): String {
    val size = case.response.length
    val whole = runCase(case, intArrayOf(size))
    for (k in 1 until size) assertEquals(whole, runCase(case, intArrayOf(k, size)), "${case.name}: split at $k of $size")
    assertEquals(whole, runCase(case, IntArray(size) { it + 1 }), "${case.name}: byte by byte")
    return whole
}

/** The exchanges RFC 9110 and RFC 9112 give as examples or rules, each checked at every split of its response. */
class ClientTableTest {
    private fun get(
        target: String,
        vararg fields: Pair<String, String>,
    ) = requestHead(Method.Get, target, *fields)

    private val hello = "Hello World! My content includes a trailing CRLF.\r\n"

    @Test
    fun rfc9110Section3_9TheHelloExchange() {
        val out =
            assertSameAtEverySplit(
                Case(
                    "RFC 9110 §3.9",
                    get("/hello.txt", "User-Agent" to "curl/7.64.1", "Host" to "www.example.com", "Accept-Language" to "en, mi"),
                    "HTTP/1.1 200 OK\r\nDate: Mon, 27 Jul 2009 12:28:53 GMT\r\nServer: Apache\r\n" +
                        "Last-Modified: Wed, 22 Jul 2009 19:15:56 GMT\r\nETag: \"34aa387-d-1568eb00\"\r\nAccept-Ranges: bytes\r\n" +
                        "Content-Length: 51\r\nVary: Accept-Encoding\r\nContent-Type: text/plain\r\n\r\n$hello",
                ),
            )
        assertTrue(
            out.startsWith(
                "written: GET /hello.txt HTTP/1.1\r\nuser-agent: curl/7.64.1\r\nhost: www.example.com\r\naccept-language: en, mi\r\n\r\n",
            ),
            out,
        )
        assertTrue(
            out.contains("message(${hello.encodeToByteArray().joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }})"),
            out,
        )
        assertTrue(out.contains("exchange Finished"), out)
        assertTrue(out.endsWith("end(End.ByPeer.Finished(kotlin.Unit, PeerReason.None, trailers=0));"), out)
    }

    @Test
    fun rfc9112Section7_1ChunkedWithTrailers() {
        val out =
            assertSameAtEverySplit(
                Case(
                    "RFC 9112 §7.1",
                    get("/", "Host" to "h", "TE" to "trailers"),
                    "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\nTrailer: Expires\r\n\r\n" +
                        "4\r\nWiki\r\n5;name=value\r\npedia\r\nE;q=\"a b\"\r\n in\r\n\r\nchunks.\r\n0\r\nExpires: Wed, 21 Oct 2015 07:28:00 GMT\r\n\r\n",
                ),
            )
        assertTrue(out.contains("message(57696b69706564696120696e0d0a0d0a6368756e6b732e)"), out)
        assertTrue(out.contains("trailers=[expires=Wed, 21 Oct 2015 07:28:00 GMT]"), out)
        assertTrue(out.contains("exchange Finished End.ByPeer.Finished(Complete, PeerReason.None, trailers=1)"), out)
    }

    @Test
    fun rfc9112Section6_3Rule1HeadAnd1xxAnd204And304HaveNoContent() {
        for ((method, response) in listOf(
            Method.Head to "HTTP/1.1 200 OK\r\nContent-Length: 51\r\n\r\n",
            Method.Get to
                "HTTP/1.1 100 Continue\r\n\r\nHTTP/1.1 102 Processing\r\n\r\nHTTP/1.1 103 Early Hints\r\nLink: </a>\r\n\r\nHTTP/1.1 204 No Content\r\n\r\n",
            Method.Get to "HTTP/1.1 304 Not Modified\r\nETag: \"x\"\r\nContent-Length: 9\r\n\r\n",
        )) {
            val out = assertSameAtEverySplit(Case("rule 1 $method", requestHead(method, "/", "Host" to "h"), response))
            assertTrue(out.contains("message();exchange Finished"), out)
            assertTrue(out.endsWith("end(End.ByPeer.Finished(kotlin.Unit, PeerReason.None, trailers=0));"), out)
        }
    }

    @Test
    fun rfc9112Section6_3Rule2ConnectSwitchesOn2xx() {
        val out =
            assertSameAtEverySplit(
                Case(
                    "RFC 9112 §3.2.3",
                    requestHead(Method.Connect, "www.example.com:80", "Host" to "www.example.com"),
                    "HTTP/1.1 200 OK\r\n\r\ntunnel",
                    upgrade = true,
                ),
            )
        assertTrue(out.startsWith("written: CONNECT www.example.com:80 HTTP/1.1\r\nhost: www.example.com\r\n\r\n"), out)
        assertTrue(out.contains("above opened;"), out)
        assertTrue(out.contains("exchange Finished End.ByPeer.Finished(Switched,"), out)
    }

    @Test
    fun rfc9112Section6_3Rule8AnHttp10ResponseWithoutLengthEndsAtClose() {
        val out =
            assertSameAtEverySplit(
                Case("rule 8", get("/", "Host" to "h"), "HTTP/1.0 200 OK\r\nContent-Type: text/plain\r\n\r\nto the end"),
            )
        assertTrue(out.contains("Framing.UntilClose;message(746f2074686520656e64);exchange Finished End.ByPeer.Finished(UntilClose,"), out)
    }

    @Test
    fun rfc9112Section9_3PersistenceIsReadFromEachSide() {
        val keep =
            assertSameAtEverySplit(
                Case("1.0 keep-alive", get("/", "Host" to "h"), "HTTP/1.0 200 OK\r\nConnection: keep-alive\r\nContent-Length: 1\r\n\r\nx"),
            )
        assertTrue(keep.contains("exchange Finished End.ByPeer.Finished(Complete,"), keep)
        val close =
            assertSameAtEverySplit(
                Case("close", get("/", "Host" to "h"), "HTTP/1.1 200 OK\r\nConnection: close\r\nContent-Length: 1\r\n\r\nx"),
            )
        assertTrue(close.contains("exchange Finished End.ByPeer.Finished(Complete,"), close)
    }

    @Test
    fun rfc9110Section8_6EqualContentLengthsReadAsOne() {
        val out =
            assertSameAtEverySplit(
                Case("42, 42", get("/", "Host" to "h"), "HTTP/1.1 200 OK\r\nContent-Length: 2, 2\r\nContent-Length: 2\r\n\r\nok"),
            )
        assertTrue(out.contains("message(6f6b);exchange Finished"), out)
    }

    @Test
    fun rfc9110Section10_1_1AFinalAnswerBeforeContinueKeepsTheContentAtEverySplit() {
        val out =
            assertSameAtEverySplit(
                Case(
                    "100-continue refused",
                    requestHead(Method.Put, "/up", "Host" to "h", "Content-Length" to "4", "Expect" to "100-continue"),
                    "HTTP/1.1 417 Expectation Failed\r\nContent-Length: 0\r\n\r\n",
                    content = listOf("da", "ta"),
                ),
            )
        assertTrue(out.startsWith("written: PUT /up HTTP/1.1\r\nhost: h\r\ncontent-length: 4\r\nexpect: 100-continue\r\n\r\n\n"), out)
    }

    @Test
    fun anHttp10RequestIsWrittenAsOne() {
        val out =
            assertSameAtEverySplit(
                Case("1.0", requestHead(Method.Get, "/", version = HttpVersion.Http10), "HTTP/1.0 200 OK\r\nContent-Length: 0\r\n\r\n"),
            )
        assertTrue(out.startsWith("written: GET / HTTP/1.0\r\n\r\n\n"), out)
    }

    @Test
    fun aHeadOverTheBoundIsRefusedFromItsHeader() {
        val small = H1Settings.Default.withHeadLimits(HeadLimits.Default.withMaxHeadBytes(64).withMaxFields(4))
        val over =
            assertSameAtEverySplit(
                Case("head bytes", get("/", "Host" to "h"), "HTTP/1.1 200 OK\r\nX: " + "a".repeat(80) + "\r\n\r\n", settings = small),
            )
        assertTrue(over.contains("End.Failed.Bound.Overrun"), over)
        val fields =
            assertSameAtEverySplit(
                Case(
                    "field count",
                    get("/", "Host" to "h"),
                    "HTTP/1.1 200 OK\r\nA: 1\r\nB: 1\r\nC: 1\r\nD: 1\r\nE: 1\r\n\r\n",
                    settings = small,
                ),
            )
        assertTrue(fields.contains("End.Failed.Bound.Overrun"), fields)
    }
}

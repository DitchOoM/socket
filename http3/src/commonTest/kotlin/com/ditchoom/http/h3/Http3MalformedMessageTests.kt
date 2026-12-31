package com.ditchoom.http.h3

import com.ditchoom.buffer.Default
import com.ditchoom.buffer.MiB
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.http.Authority
import com.ditchoom.http.Method
import com.ditchoom.http.RequestTarget
import com.ditchoom.http.Status
import com.ditchoom.http.h3.client.Http3Connection
import com.ditchoom.http.h3.client.Http3Request
import com.ditchoom.http.h3.client.Http3Response
import com.ditchoom.http.h3.server.Http3ServerConnection
import com.ditchoom.http.h3.server.Http3ServerRequest
import com.ditchoom.io.read
import com.ditchoom.io.retainAll
import com.ditchoom.leakkit.leaked
import com.ditchoom.outcome.orReturn
import com.ditchoom.testkit.flight.recordedTest
import com.ditchoom.testshared.FixtureBuffers
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.coroutineScope
import kotlin.reflect.KClass
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.fail

/**
 * RFC 9114 §4.1.2, §4.2, §4.3: a malformed message is a **stream** error (`H3_MESSAGE_ERROR`), both roles, and a message
 * is never reported complete with bytes missing. Each row is one rule; each is delivered whole and split in two at every
 * byte, read both by `readAll` on [Http3Response.body] / [Http3ServerRequest.body] and by `nextBodyChunk` to its end.
 */
class Http3MalformedMessageTests {
    /** wasm's linear memory is not garbage collected: the buffers the fixtures took go back when each test is over. */
    @AfterTest
    fun giveBackFixtureBuffers() = FixtureBuffers.releaseAll()

    private fun frame(frame: Http3Frame) = H3Wire.frame(frame)

    private fun headers(vararg fields: Pair<String, String>) = H3Wire.headers(*fields)

    private fun data(text: String) = H3Wire.data(text)

    private fun dataCutShort(
        promised: Int,
        text: String,
    ) = H3Wire.dataCutShort(promised, text)

    /** What reading a message to its end came to. */
    private sealed interface Outcome {
        data class Complete(
            val contentBytes: Int,
        ) : Outcome

        data class Failed(
            val error: Throwable,
        ) : Outcome

        /** The server rejected the message at its head: the handler never ran. */
        data object NotReached : Outcome
    }

    private enum class Read { Full, Chunks }

    private fun splits(bytes: List<Int>): List<List<List<Int>>> =
        listOf(listOf(bytes)) + (1 until bytes.size).map { listOf(bytes.subList(0, it), bytes.subList(it, bytes.size)) }

    // --- the rows ----------------------------------------------------------------------------------------------------

    /** One rule: the message's frames, how the stream ends, and the violation expected, or null for a message that is fine. */
    private class Row(
        val rule: String,
        val bytes: List<Int>,
        val ending: PeerEnd = PeerEnd.Fin,
        val violation: KClass<out Http3Violation>?,
        val method: String = "GET",
        /** The content a well-formed row delivers. */
        val content: Int = 0,
    )

    private val requestHead =
        arrayOf(":method" to "GET", ":scheme" to "https", ":authority" to "h.test", ":path" to "/")

    private fun request(vararg extra: Pair<String, String>) = headers(*requestHead, *extra)

    private fun httpRequest(vararg extra: Pair<String, String>) =
        headers(":method" to "GET", ":scheme" to "http", ":authority" to "h.test", ":path" to "/", *extra)

    private val requestRows: List<Row> =
        listOf(
            Row("a plain request is fine", request(), violation = null),
            Row("te: trailers is the one te allowed", request("te" to "trailers"), violation = null),
            Row("upper-case field name", request("X-Custom" to "1"), violation = Http3Violation.Fields.FieldNameNotLowercase::class),
            Row("connection", request("connection" to "keep-alive"), violation = Http3Violation.Fields.ConnectionSpecificField::class),
            Row("keep-alive", request("keep-alive" to "5"), violation = Http3Violation.Fields.ConnectionSpecificField::class),
            Row("proxy-connection", request("proxy-connection" to "x"), violation = Http3Violation.Fields.ConnectionSpecificField::class),
            Row(
                "transfer-encoding",
                request("transfer-encoding" to "chunked"),
                violation = Http3Violation.Fields.ConnectionSpecificField::class,
            ),
            Row("upgrade", request("upgrade" to "websocket"), violation = Http3Violation.Fields.ConnectionSpecificField::class),
            Row("te other than trailers", request("te" to "gzip"), violation = Http3Violation.Fields.ConnectionSpecificField::class),
            Row(
                "duplicate :method",
                headers(
                    ":method" to "GET",
                    ":method" to "POST",
                    ":scheme" to "https",
                    ":authority" to "h.test",
                    ":path" to "/",
                ),
                violation = Http3Violation.PseudoHeaders.DuplicatePseudoHeader::class,
            ),
            Row(
                "no :method",
                headers(":scheme" to "https", ":authority" to "h.test", ":path" to "/"),
                violation = Http3Violation.PseudoHeaders.MissingPseudoHeader::class,
            ),
            Row(
                "no :scheme",
                headers(":method" to "GET", ":authority" to "h.test", ":path" to "/"),
                violation = Http3Violation.PseudoHeaders.MissingPseudoHeader::class,
            ),
            Row(
                "no :path",
                headers(":method" to "GET", ":scheme" to "https", ":authority" to "h.test"),
                violation = Http3Violation.PseudoHeaders.MissingPseudoHeader::class,
            ),
            Row(
                "no mandatory pseudo-header at all",
                headers("x-a" to "1"),
                violation = Http3Violation.PseudoHeaders.MissingPseudoHeader::class,
            ),
            Row(
                "a :path that is a URL",
                headers(":method" to "GET", ":scheme" to "https", ":authority" to "h.test", ":path" to "https://g.test/"),
                violation = Http3Violation.Fields.InvalidFieldValue::class,
            ),
            Row(
                "a :path of * on a GET",
                headers(":method" to "GET", ":scheme" to "https", ":authority" to "h.test", ":path" to "*"),
                violation = Http3Violation.Fields.InvalidFieldValue::class,
            ),
            Row(
                "a :path of * on an OPTIONS",
                headers(":method" to "OPTIONS", ":scheme" to "https", ":authority" to "h.test", ":path" to "*"),
                violation = null,
            ),
            // RFC 9114 section 4.3.1: :authority or Host, neither empty, and the same host and port in both.
            Row("host beside :authority names the same host", request("host" to "H.test:443"), violation = null),
            Row(
                "a request with host alone",
                headers(":method" to "GET", ":scheme" to "https", ":path" to "/", "host" to "h.test"),
                violation = null,
            ),
            Row(
                "a request with neither host nor :authority",
                headers(":method" to "GET", ":scheme" to "https", ":path" to "/"),
                violation = Http3Violation.PseudoHeaders.MissingAuthority::class,
            ),
            Row(
                "a request of a scheme without an authority",
                headers(":method" to "GET", ":scheme" to "urn", ":path" to "/"),
                violation = null,
            ),
            Row(
                "an empty :authority",
                headers(":method" to "GET", ":scheme" to "https", ":path" to "/", ":authority" to ""),
                violation = Http3Violation.PseudoHeaders.InvalidAuthority::class,
            ),
            Row(
                "an empty host alone",
                headers(":method" to "GET", ":scheme" to "https", ":path" to "/", "host" to ""),
                violation = Http3Violation.PseudoHeaders.InvalidAuthority::class,
            ),
            Row(
                "a host that is a number in another form",
                headers(":method" to "GET", ":scheme" to "https", ":path" to "/", "host" to "127.1"),
                violation = Http3Violation.PseudoHeaders.InvalidAuthority::class,
            ),
            Row(
                "a host with userinfo",
                headers(":method" to "GET", ":scheme" to "https", ":path" to "/", "host" to "user@h.test"),
                violation = Http3Violation.PseudoHeaders.InvalidAuthority::class,
            ),
            Row(
                "an :authority with userinfo",
                headers(":method" to "GET", ":scheme" to "https", ":path" to "/", ":authority" to "user@h.test"),
                violation = Http3Violation.PseudoHeaders.InvalidAuthority::class,
            ),
            Row(
                "a host that is another host",
                request("host" to "g.test"),
                violation = Http3Violation.PseudoHeaders.HostNotAuthority::class,
            ),
            Row(
                "a host that is another port",
                request("host" to "h.test:80"),
                violation = Http3Violation.PseudoHeaders.HostNotAuthority::class,
            ),
            Row(
                "a second host",
                request("host" to "h.test", "host" to "h.test"),
                violation = Http3Violation.PseudoHeaders.SecondHost::class,
            ),
            // RFC 9114 section 4.3.1 and RFC 3986 section 6.2.3: a port that is left out is the scheme's, and the scheme is the request's own.
            Row("an http request: host with the port 80 beside :authority without", httpRequest("host" to "h.test:80"), violation = null),
            Row(
                "an http request: host with the port 443",
                httpRequest("host" to "h.test:443"),
                violation = Http3Violation.PseudoHeaders.HostNotAuthority::class,
            ),
            Row("a host with an empty port beside :authority", request("host" to "h.test:"), violation = null),
            Row(
                "an :authority with an empty port beside host",
                headers(
                    ":method" to "GET",
                    ":scheme" to "https",
                    ":path" to "/",
                    ":authority" to "h.test:",
                    "host" to "h.test",
                ),
                violation = null,
            ),
            Row(
                "an empty port is the scheme's: 80 over http",
                headers(":method" to "GET", ":scheme" to "http", ":authority" to "h.test:", ":path" to "/", "host" to "h.test:80"),
                violation = null,
            ),
            Row(
                "a CONNECT without :authority",
                headers(":method" to "CONNECT"),
                violation = Http3Violation.PseudoHeaders.MissingPseudoHeader::class,
            ),
            Row(
                "unknown pseudo-header",
                headers(":nope" to "1", *requestHead),
                violation = Http3Violation.PseudoHeaders.UnexpectedPseudoHeader::class,
            ),
            Row(
                "a response pseudo-header in a request",
                headers(":status" to "200", *requestHead),
                violation = Http3Violation.PseudoHeaders.UnexpectedPseudoHeader::class,
            ),
            Row(
                "pseudo-header after a regular field",
                headers(
                    ":method" to "GET",
                    "accept" to "*/*",
                    ":scheme" to "https",
                    ":authority" to "h.test",
                    ":path" to "/",
                ),
                violation = Http3Violation.PseudoHeaders.PseudoHeaderAfterRegularField::class,
            ),
            Row(
                "content-length not a number",
                request("content-length" to "abc"),
                violation = Http3Violation.Message.InvalidContentLength::class,
            ),
            Row(
                "content-length negative",
                request("content-length" to "-1"),
                violation = Http3Violation.Message.InvalidContentLength::class,
            ),
            Row(
                "two different content-lengths",
                request("content-length" to "3", "content-length" to "4"),
                violation = Http3Violation.Message.InvalidContentLength::class,
            ),
            Row(
                "a CONNECT with :scheme",
                headers(":method" to "CONNECT", ":scheme" to "https", ":authority" to "h.test"),
                violation = Http3Violation.PseudoHeaders.UnexpectedPseudoHeader::class,
            ),
            Row("content-length 0, no content", request("content-length" to "0"), violation = null),
            Row("content-length 5 met by one DATA", request("content-length" to "5") + data("hello"), violation = null, content = 5),
            Row(
                "content-length 5 met by two DATA",
                request("content-length" to "5") + data("he") + data("llo"),
                violation = null,
                content = 5,
            ),
            Row(
                "content-length repeated and agreeing",
                request("content-length" to "5", "content-length" to "5") + data("hello"),
                violation = null,
                content = 5,
            ),
            Row(
                "content longer than content-length",
                request("content-length" to "3") + data("hello"),
                violation = Http3Violation.Message.ContentLengthMismatch::class,
            ),
            Row(
                "content longer than content-length, across frames",
                request("content-length" to "3") + data("he") + data("llo"),
                violation = Http3Violation.Message.ContentLengthMismatch::class,
            ),
            Row(
                "content shorter than content-length at FIN",
                request("content-length" to "5") + data("he"),
                violation = Http3Violation.Message.ContentLengthMismatch::class,
            ),
            Row(
                "no content at FIN under a content-length",
                request("content-length" to "5"),
                violation = Http3Violation.Message.ContentLengthMismatch::class,
            ),
            Row(
                "content shorter than content-length before trailers",
                request("content-length" to "5") + data("he") + headers("x-t" to "1"),
                violation = Http3Violation.Message.ContentLengthMismatch::class,
            ),
            Row("a trailer section is fine", request() + data("hi") + headers("x-t" to "1"), violation = null, content = 2),
            Row(
                "a pseudo-header in trailers",
                request() + data("hi") + headers(":path" to "/"),
                violation = Http3Violation.PseudoHeaders.UnexpectedPseudoHeader::class,
            ),
            Row(
                "upper-case trailer name",
                request() + data("hi") + headers("X-T" to "1"),
                violation = Http3Violation.Fields.FieldNameNotLowercase::class,
            ),
            Row(
                "connection-specific trailer",
                request() + data("hi") + headers("connection" to "close"),
                violation = Http3Violation.Fields.ConnectionSpecificField::class,
            ),
            Row("FIN inside a DATA frame", request() + dataCutShort(5, "he"), violation = Http3Violation.Frame.FrameTruncatedAtEnd::class),
            Row(
                "RESET inside a DATA frame",
                request() + dataCutShort(5, "he"),
                ending = PeerEnd.Reset(0x1234),
                violation = Http3Violation.StreamResetByPeer::class,
            ),
            Row(
                "RESET between frames",
                request() + data("hi"),
                ending = PeerEnd.Reset(0x1234),
                violation = Http3Violation.StreamResetByPeer::class,
            ),
            Row("a NUL in a value", request("x-a" to "a\u0000b"), violation = Http3Violation.Fields.InvalidFieldValue::class),
            Row("a CR in a value", request("x-a" to "a\rb"), violation = Http3Violation.Fields.InvalidFieldValue::class),
            Row("a LF in a value", request("x-a" to "a\nb"), violation = Http3Violation.Fields.InvalidFieldValue::class),
            Row("a DEL in a value", request("x-a" to "a\u007fb"), violation = Http3Violation.Fields.InvalidFieldValue::class),
            Row("a leading space in a value", request("x-a" to " a"), violation = Http3Violation.Fields.InvalidFieldValue::class),
            Row("a trailing space in a value", request("x-a" to "a "), violation = Http3Violation.Fields.InvalidFieldValue::class),
            Row("a leading tab in a value", request("x-a" to "\ta"), violation = Http3Violation.Fields.InvalidFieldValue::class),
            Row("a trailing tab in a value", request("x-a" to "a\t"), violation = Http3Violation.Fields.InvalidFieldValue::class),
            Row("a space in a field name", request("x a" to "1"), violation = Http3Violation.Fields.InvalidFieldName::class),
            Row("a colon inside a field name", request("x:a" to "1"), violation = Http3Violation.Fields.InvalidFieldName::class),
            Row(
                "a control character in a field name",
                request("x\u0001a" to "1"),
                violation = Http3Violation.Fields.InvalidFieldName::class,
            ),
            Row("an empty field name", request("" to "1"), violation = Http3Violation.Fields.InvalidFieldName::class),
            Row("an inner space and tab in a value are fine", request("x-a" to "a b\tc"), violation = null),
            Row("an empty value is fine", request("x-a" to ""), violation = null),
            Row("a non-ASCII value is fine (obs-text)", request("x-a" to "caf\u00e9"), violation = null),
            Row("every tchar in a field name is fine", request("!#$%&'*+-.^_`|~0z" to "1"), violation = null),
            Row(
                "an empty :path for https",
                headers(":method" to "GET", ":scheme" to "https", ":authority" to "h.test", ":path" to ""),
                violation = Http3Violation.PseudoHeaders.EmptyPseudoHeader::class,
            ),
            Row(
                "an empty :path for http",
                headers(":method" to "GET", ":scheme" to "http", ":authority" to "h.test", ":path" to ""),
                violation = Http3Violation.PseudoHeaders.EmptyPseudoHeader::class,
            ),
            Row(
                "a NUL in :path",
                headers(":method" to "GET", ":scheme" to "https", ":authority" to "h.test", ":path" to "/a\u0000"),
                violation = Http3Violation.Fields.InvalidFieldValue::class,
            ),
            Row(
                "a CRLF in :authority",
                headers(":method" to "GET", ":scheme" to "https", ":authority" to "h.test\r\nx: y", ":path" to "/"),
                violation = Http3Violation.Fields.InvalidFieldValue::class,
            ),
            Row(
                "a CR in a trailer value",
                request() + data("hi") + headers("x-t" to "a\rb"),
                violation = Http3Violation.Fields.InvalidFieldValue::class,
            ),
            Row(
                "a space in a trailer name",
                request() + data("hi") + headers("x t" to "1"),
                violation = Http3Violation.Fields.InvalidFieldName::class,
            ),
        )

    private fun response(vararg fields: Pair<String, String>) = headers(*fields)

    private val responseRows: List<Row> =
        listOf(
            Row("a plain response is fine", response(":status" to "200") + data("hi"), violation = null, content = 2),
            Row(
                "upper-case field name",
                response(":status" to "200", "Content-Type" to "x"),
                violation = Http3Violation.Fields.FieldNameNotLowercase::class,
            ),
            Row(
                "connection",
                response(":status" to "200", "connection" to "close"),
                violation = Http3Violation.Fields.ConnectionSpecificField::class,
            ),
            Row(
                "keep-alive",
                response(":status" to "200", "keep-alive" to "5"),
                violation = Http3Violation.Fields.ConnectionSpecificField::class,
            ),
            Row(
                "proxy-connection",
                response(":status" to "200", "proxy-connection" to "x"),
                violation = Http3Violation.Fields.ConnectionSpecificField::class,
            ),
            Row(
                "transfer-encoding",
                response(":status" to "200", "transfer-encoding" to "chunked"),
                violation = Http3Violation.Fields.ConnectionSpecificField::class,
            ),
            Row(
                "upgrade",
                response(":status" to "200", "upgrade" to "h2c"),
                violation = Http3Violation.Fields.ConnectionSpecificField::class,
            ),
            Row(
                "te in a response",
                response(":status" to "200", "te" to "gzip"),
                violation = Http3Violation.Fields.ConnectionSpecificField::class,
            ),
            Row(
                "duplicate :status",
                response(":status" to "200", ":status" to "200"),
                violation = Http3Violation.PseudoHeaders.DuplicatePseudoHeader::class,
            ),
            Row(
                "a request pseudo-header in a response",
                response(":status" to "200", ":method" to "GET"),
                violation = Http3Violation.PseudoHeaders.UnexpectedPseudoHeader::class,
            ),
            Row(
                "pseudo-header after a regular field",
                response("server" to "x", ":status" to "200"),
                violation = Http3Violation.PseudoHeaders.PseudoHeaderAfterRegularField::class,
            ),
            Row("a :status under 100", response(":status" to "99"), violation = Http3Violation.PseudoHeaders.StatusNotNumeric::class),
            Row("a :status over 599", response(":status" to "600"), violation = Http3Violation.PseudoHeaders.StatusNotNumeric::class),
            Row(
                "content-length not a number",
                response(":status" to "200", "content-length" to "1x"),
                violation = Http3Violation.Message.InvalidContentLength::class,
            ),
            Row(
                "two different content-lengths",
                response(":status" to "200", "content-length" to "3", "content-length" to "4"),
                violation = Http3Violation.Message.InvalidContentLength::class,
            ),
            Row(
                "content-length 5 met",
                response(":status" to "200", "content-length" to "5") + data("he") + data("llo"),
                violation = null,
                content = 5,
            ),
            Row(
                "content longer than content-length",
                response(":status" to "200", "content-length" to "3") + data("hello"),
                violation = Http3Violation.Message.ContentLengthMismatch::class,
            ),
            Row(
                "content shorter than content-length at FIN",
                response(":status" to "200", "content-length" to "5") + data("he"),
                violation = Http3Violation.Message.ContentLengthMismatch::class,
            ),
            Row(
                "no content at FIN under a content-length",
                response(":status" to "200", "content-length" to "5"),
                violation = Http3Violation.Message.ContentLengthMismatch::class,
            ),
            Row(
                "content shorter than content-length before trailers",
                response(":status" to "200", "content-length" to "5") + data("he") + headers("x-t" to "1"),
                violation = Http3Violation.Message.ContentLengthMismatch::class,
            ),
            Row(
                "HEAD: content-length without content is legal",
                response(":status" to "200", "content-length" to "5"),
                violation = null,
                method = "HEAD",
            ),
            Row("204: content-length without content is legal", response(":status" to "204", "content-length" to "5"), violation = null),
            Row("304: content-length without content is legal", response(":status" to "304", "content-length" to "5"), violation = null),
            Row(
                "a 1xx is interim, the final response follows",
                response(":status" to "103", "content-length" to "9") + response(":status" to "200", "content-length" to "2") + data("hi"),
                violation = null,
                content = 2,
            ),
            Row(
                "CONNECT 200 has no content-length to hold",
                response(":status" to "200", "content-length" to "5"),
                violation = null,
                method = "CONNECT",
            ),
            Row(
                "a trailer section is fine",
                response(":status" to "200") + data("hi") + headers("x-t" to "1"),
                violation = null,
                content = 2,
            ),
            Row(
                "a pseudo-header in trailers",
                response(":status" to "200") + data("hi") + headers(":status" to "200"),
                violation = Http3Violation.PseudoHeaders.UnexpectedPseudoHeader::class,
            ),
            Row(
                "upper-case trailer name",
                response(":status" to "200") + data("hi") + headers("X-T" to "1"),
                violation = Http3Violation.Fields.FieldNameNotLowercase::class,
            ),
            Row(
                "connection-specific trailer",
                response(":status" to "200") + data("hi") + headers("keep-alive" to "1"),
                violation = Http3Violation.Fields.ConnectionSpecificField::class,
            ),
            Row(
                "FIN inside a DATA frame",
                response(":status" to "200") + dataCutShort(5, "he"),
                violation = Http3Violation.Frame.FrameTruncatedAtEnd::class,
            ),
            Row(
                "RESET inside a DATA frame",
                response(":status" to "200") + dataCutShort(5, "he"),
                ending = PeerEnd.Reset(0x1234),
                violation = Http3Violation.StreamResetByPeer::class,
            ),
            Row(
                "RESET between frames",
                response(":status" to "200") + data("hi"),
                ending = PeerEnd.Reset(0x1234),
                violation = Http3Violation.StreamResetByPeer::class,
            ),
            Row(
                "a NUL in a value",
                response(":status" to "200", "x-a" to "a\u0000b"),
                violation = Http3Violation.Fields.InvalidFieldValue::class,
            ),
            Row(
                "a CR in a value",
                response(":status" to "200", "x-a" to "a\rb"),
                violation = Http3Violation.Fields.InvalidFieldValue::class,
            ),
            Row(
                "a LF in a value",
                response(":status" to "200", "x-a" to "a\nb"),
                violation = Http3Violation.Fields.InvalidFieldValue::class,
            ),
            Row(
                "a DEL in a value",
                response(":status" to "200", "x-a" to "a\u007fb"),
                violation = Http3Violation.Fields.InvalidFieldValue::class,
            ),
            Row(
                "a leading space in a value",
                response(":status" to "200", "x-a" to " a"),
                violation = Http3Violation.Fields.InvalidFieldValue::class,
            ),
            Row(
                "a trailing space in a value",
                response(":status" to "200", "x-a" to "a "),
                violation = Http3Violation.Fields.InvalidFieldValue::class,
            ),
            Row(
                "a leading tab in a value",
                response(":status" to "200", "x-a" to "\ta"),
                violation = Http3Violation.Fields.InvalidFieldValue::class,
            ),
            Row(
                "a trailing tab in a value",
                response(":status" to "200", "x-a" to "a\t"),
                violation = Http3Violation.Fields.InvalidFieldValue::class,
            ),
            Row(
                "a space in a field name",
                response(":status" to "200", "x a" to "1"),
                violation = Http3Violation.Fields.InvalidFieldName::class,
            ),
            Row(
                "a colon inside a field name",
                response(":status" to "200", "x:a" to "1"),
                violation = Http3Violation.Fields.InvalidFieldName::class,
            ),
            Row(
                "a control character in a field name",
                response(":status" to "200", "x\u0001a" to "1"),
                violation = Http3Violation.Fields.InvalidFieldName::class,
            ),
            Row("an empty field name", response(":status" to "200", "" to "1"), violation = Http3Violation.Fields.InvalidFieldName::class),
            Row("an inner space and tab in a value are fine", response(":status" to "200", "x-a" to "a b\tc"), violation = null),
            Row("an empty value is fine", response(":status" to "200", "x-a" to ""), violation = null),
            Row("a non-ASCII value is fine (obs-text)", response(":status" to "200", "x-a" to "caf\u00e9"), violation = null),
            Row("every tchar in a field name is fine", response(":status" to "200", "!#$%&'*+-.^_`|~0z" to "1"), violation = null),
            Row(
                "a LF in a trailer value",
                response(":status" to "200") + data("hi") + headers("x-t" to "a\nb"),
                violation = Http3Violation.Fields.InvalidFieldValue::class,
            ),
            Row(
                "a trailing space in a trailer value",
                response(":status" to "200") + data("hi") + headers("x-t" to "a "),
                violation = Http3Violation.Fields.InvalidFieldValue::class,
            ),
            Row(
                "CONNECT 404 is no tunnel: its content-length is held",
                response(":status" to "404", "content-length" to "5") + data("he"),
                violation = Http3Violation.Message.ContentLengthMismatch::class,
                method = "CONNECT",
            ),
            Row(
                "CONNECT 200 tunnel carries more than its content-length without error",
                response(":status" to "200", "content-length" to "3") + data("hello"),
                violation = null,
                method = "CONNECT",
                content = 5,
            ),
        )

    // --- client role -------------------------------------------------------------------------------------------------

    private suspend fun clientOutcome(
        row: Row,
        pieces: List<List<Int>>,
        read: Read,
    ): Pair<Outcome, ScriptedPeer> {
        val peer = ScriptedPeer(pieces, row.ending)
        var outcome: Outcome = Outcome.NotReached
        val quic = FakeQuicConnection(uniSinks(*clientUniIds), incoming = emptyList(), bidi = ArrayDeque(listOf(FakeStream(0, peer))))
        val link = QuicLink(quic, TransportConfig.Default.leaked())
        coroutineScope {
            val connection = Http3Connection.bootstrap(this, link, TransportConfig.Default.leaked())
            outcome =
                try {
                    val response =
                        connection.request(
                            Http3Request(method = Method(row.method), authority = Authority("h.test"), path = RequestTarget("/")),
                        )
                    try {
                        Outcome.Complete(
                            readContent(read, {
                                response.body
                                    .retainAll(64.MiB)
                                    .orReturn { throw AssertionError("body: $it") }
                                    .use { it.contiguous() }
                            }, { response.body.read { copy() }.fold({ it }, { null }) }),
                        )
                    } finally {
                        response.close()
                    }
                } catch (e: Http3StreamException) {
                    Outcome.Failed(e)
                }
            assertNull(
                connection.connectionErrorOrNull.takeIf {
                    row.violation != null && row.violation.isStreamError()
                },
                "a malformed message is the stream's error, not the connection's",
            )
        }
        // Every one of the thousands of connections a sweep makes gives its memory back: wasm's linear memory is never collected.
        quic.dropKept()
        link.releasePool()
        return outcome to peer
    }

    private fun KClass<out Http3Violation>.isStreamError() =
        this != Http3Violation.Frame.FrameTruncatedAtEnd::class && this != Http3Violation.StreamResetByPeer::class

    private suspend fun readContent(
        read: Read,
        full: suspend () -> ReadBuffer,
        next: suspend () -> ReadBuffer?,
    ): Int =
        when (read) {
            Read.Full -> full().let { it.remaining() }
            Read.Chunks -> {
                var total = 0
                while (true) total += (next() ?: break).remaining()
                total
            }
        }

    private fun check(
        role: String,
        row: Row,
        pieces: List<List<Int>>,
        outcome: Outcome,
        peer: ScriptedPeer,
        read: Read,
    ) {
        val where = "$role / ${row.rule} / read=$read / split at ${pieces.first().size}${if (pieces.size == 1) " (whole)" else ""}"
        val expected = row.violation
        when (outcome) {
            Outcome.NotReached -> fail("$where: the message was not read")
            is Outcome.Complete ->
                if (expected != null) {
                    fail("$where: reported complete with $outcome; expected ${expected.simpleName}")
                } else {
                    assertEquals(row.content, outcome.contentBytes, "$where: the content delivered")
                }
            is Outcome.Failed -> {
                if (expected == null) fail("$where: a well-formed message failed with ${outcome.error}")
                val violation = (outcome.error as Http3StreamException).violation
                assertIs<Http3Violation>(violation, where)
                assertEquals(expected, violation::class, "$where: $violation")
                if (violation.errorCode == Http3ErrorCode.MESSAGE_ERROR) {
                    // Once the peer's FIN has been read the stream is over in both directions, so there is nothing to reset.
                    if (!peer.finDelivered) {
                        assertEquals(
                            Http3ErrorCode.MESSAGE_ERROR,
                            peer.endedWith,
                            "$where: a malformed message resets its stream with H3_MESSAGE_ERROR",
                        )
                    }
                }
            }
        }
    }

    private fun clientRows(rows: List<Row>) =
        recordedTest {
            for (row in rows) {
                for (pieces in splits(row.bytes)) {
                    for (read in Read.entries) {
                        val (outcome, peer) = clientOutcome(row, pieces, read)
                        check("client", row, pieces, outcome, peer, read)
                    }
                }
            }
        }

    @Test
    fun theClientHoldsEveryResponseRuleAtEveryByte() = clientRows(responseRows)

    // --- server role -------------------------------------------------------------------------------------------------

    private suspend fun serverOutcome(
        row: Row,
        pieces: List<List<Int>>,
        read: Read,
    ): Pair<Outcome, ScriptedPeer> {
        val peer = ScriptedPeer(pieces, row.ending)
        var outcome: Outcome = Outcome.NotReached
        val control = H3Wire.control(2, Http3Setting(Http3SettingId.QPACK_MAX_TABLE_CAPACITY, 0L))
        lateinit var link: QuicLink
        coroutineScope {
            val connection =
                FakeQuicConnection(
                    uniSinks(*serverUniIds),
                    incoming =
                        listOf(control, peerStream(0, peer)).let {
                            kotlinx.coroutines.flow.flow {
                                it.forEach { s ->
                                    emit(s)
                                }
                            }
                        },
                )
            val config = TransportConfig.Default.leaked()
            link = QuicLink(connection, config)
            Http3ServerConnection(this, link, config.inCallersSteps(), 0.bytes, onRequest = {
                outcome =
                    try {
                        Outcome.Complete(
                            readContent(read, {
                                request.body
                                    .retainAll(64.MiB)
                                    .orReturn { throw AssertionError("body: $it") }
                                    .use { it.contiguous() }
                            }, { request.body.read { copy() }.fold({ it }, { null }) }),
                        )
                    } catch (e: Http3StreamException) {
                        Outcome.Failed(e)
                    }
                // The handler saw the message; whatever it concluded, the server owns the stream's fate.
                respond(h3Head(Status.Ok))
            }).serve()
            assertFalse(
                connection.closeErrorCode.isCompleted && row.violation?.isStreamError() == true,
                "${row.rule}: a malformed message must not close the connection",
            )
        }
        link.releasePool()
        return outcome to peer
    }

    @Test
    fun theServerHoldsEveryRequestRuleAtEveryByte() =
        recordedTest {
            for (row in requestRows) {
                for (pieces in splits(row.bytes)) {
                    for (read in Read.entries) {
                        val (outcome, peer) = serverOutcome(row, pieces, read)
                        // A request rejected at its HEADERS never reaches the handler: the stream's reset is the report.
                        if (outcome == Outcome.NotReached) {
                            val expected = row.violation ?: fail("${row.rule}: a well-formed request never reached the handler")
                            assertEquals(
                                Http3ErrorCode.MESSAGE_ERROR,
                                peer.endedWith,
                                "${row.rule}: rejected at the head with ${expected.simpleName}",
                            )
                        } else {
                            check("server", row, pieces, outcome, peer, read)
                        }
                    }
                }
            }
        }

    // --- the head rules alone, which name the violation the exchange tests can only see as a reset ------------------

    private fun firstSectionOf(bytes: List<Int>): List<QpackHeaderField> {
        val buf = FixtureBuffers.allocate(bytes.size.bytes)
        for (b in bytes) buf.writeByte(b.toByte())
        buf.resetForRead()
        val head = HandwrittenHttp3FrameCodec.decode(buf, com.ditchoom.buffer.codec.DecodeContext.Empty) as Http3Frame.Headers
        return QpackFieldSectionCodec.decode(head.encodedFieldSection, com.ditchoom.buffer.codec.DecodeContext.Empty)
    }

    private fun violationOf(block: () -> Unit): KClass<out Http3Violation>? =
        try {
            block()
            null
        } catch (e: Http3StreamException) {
            e.violation::class
        }

    @Test
    fun aRequestIsForOneAuthority() {
        fun authority(vararg fields: Pair<String, String>): String =
            when (val read = Http3MessageRules.request(sectionOf(fields.map { QpackHeaderField(it.first, it.second) }))) {
                is Http3MessageRules.Request.Plain -> read.authority.toString()
                is Http3MessageRules.Request.Connect -> "CONNECT ${read.authority}"
            }
        val get = arrayOf(":method" to "GET", ":scheme" to "https", ":path" to "/")
        assertEquals("h.test", authority(*get, ":authority" to "h.test", "host" to "H.TEST:443"))
        assertEquals("h.test:1", authority(*get, "host" to "h.test:1"))
        // RFC 3986 section 3.2.3: a colon with no port names none, and the authority handed up has none.
        assertEquals("h.test", authority(*get, ":authority" to "h.test:"))
        assertEquals("h.test", authority(*get, "host" to "h.test:"))
        assertEquals("CONNECT h.test", authority(":method" to "CONNECT", ":authority" to "h.test:"))
        assertEquals("RequestAuthority.Unnamed", authority(":method" to "GET", ":scheme" to "urn", ":path" to "/"))
        assertEquals("CONNECT h.test:80", authority(":method" to "CONNECT", ":authority" to "h.test:80"))
    }

    @Test
    fun theHeadRulesNameTheirViolation() {
        for (row in requestRows) {
            val fields = firstSectionOf(row.bytes)
            val got = violationOf { Http3MessageRules.request(sectionOf(fields)) }
            if (got != null) assertEquals(row.violation, got, "request / ${row.rule}")
            if (row.violation == null) assertNull(got, "request / ${row.rule}")
        }
        for (row in responseRows) {
            val fields = firstSectionOf(row.bytes)
            val status = fields.first { it.name == ":status" }.value.toIntOrNull()
            if (status == null || status !in 100..599) continue
            val got = violationOf { Http3MessageRules.response(sectionOf(fields), status, row.method) }
            if (got != null) assertEquals(row.violation, got, "response / ${row.rule}")
            if (row.violation == null) assertNull(got, "response / ${row.rule}")
        }
    }
}

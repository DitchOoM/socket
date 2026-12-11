package com.ditchoom.http.h1

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.readString
import com.ditchoom.buffer.writeString
import com.ditchoom.http.FieldList
import com.ditchoom.http.FieldNames
import com.ditchoom.http.HeadLimits
import com.ditchoom.http.HttpVersion
import com.ditchoom.http.InvalidSyntax
import com.ditchoom.http.Method
import com.ditchoom.http.RequestHead
import com.ditchoom.http.RequestTarget
import com.ditchoom.http.ResponseHead
import com.ditchoom.http.Status
import com.ditchoom.sansio.FieldName
import com.ditchoom.sansio.Fields
import com.ditchoom.sansio.Put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class WriterTest {
    private val factory = BufferFactory.managed()

    private fun written(write: (com.ditchoom.buffer.WriteBuffer) -> Put): String {
        val out = factory.allocate(1024.bytes)
        assertEquals(Put.Taken, write(out))
        out.resetForRead()
        return out.readString(out.remaining())
    }

    private fun fields(vararg pairs: Pair<FieldName, String>): FieldList =
        FieldList(factory).apply {
            pairs.forEach { add(it.first, it.second) }
        }

    @Test
    fun aRequestHeadIsWrittenAsRfc9112SpellsItAndReadsBackTheSame() {
        val head =
            RequestHead(
                Method.Post,
                RequestTarget("/upload?x=1"),
                HttpVersion.Http11,
                fields(FieldNames.Host to "example.com", FieldNames.ContentLength to "5", FieldNames.of("X-Trace") to "a b"),
            )
        val text = written { H1Writer.write(head, it) }
        assertEquals("POST /upload?x=1 HTTP/1.1\r\nhost: example.com\r\ncontent-length: 5\r\nx-trace: a b\r\n\r\n", text)
        assertEquals(H1Writer.size(head), text.length)
        assertEquals(
            "REQ POST /upload?x=1 HTTP/1.1 Origin [host=example.com][content-length=5][x-trace=a b] Framing.length(5) KeepAlive " +
                "bytes=${text.length} consumed=${text.length}",
            parseRequest(bytes(text)),
        )
    }

    @Test
    fun aResponseHeadCarriesTheRegisteredReasonOrAnEmptyOne() {
        assertEquals(
            "HTTP/1.1 404 Not Found\r\ncontent-length: 0\r\n\r\n",
            written { H1Writer.write(ResponseHead(Status.NotFound, HttpVersion.Http11, fields(FieldNames.ContentLength to "0")), it) },
        )
        assertEquals("HTTP/1.1 299 \r\n\r\n", written { H1Writer.write(ResponseHead(Status(299), HttpVersion.Http11, Fields.Empty), it) })
    }

    @Test
    fun aParsedHeadCopiesOutAndWritesBackByteForByte() {
        val text = "GET /a HTTP/1.1\r\nhost: h\r\nx-y: 1, 2\r\n\r\n"
        val copy = RequestParser(HeadLimits.Default).parse(offer(bytes(text)), { error("more") }, { it.toHead(factory) }, { error("$it") })
        assertEquals(text, written { H1Writer.write(copy, it) })
    }

    @Test
    fun withTooLittleRoomNothingIsWritten() {
        val head = RequestHead(Method.Get, RequestTarget.Root, HttpVersion.Http11, fields(FieldNames.Host to "h"))
        val out = factory.allocate((H1Writer.size(head) - 1).bytes)
        assertEquals(Put.Full, H1Writer.write(head, out))
        assertEquals(0, out.position())
    }

    @Test
    fun chunkedFramingIsWrittenAndDecodesBack() {
        val text =
            written {
                H1Writer.writeChunkSizeLine(26, it)
                it.writeString("abcdefghijklmnopqrstuvwxyz")
                H1Writer.writeChunkEnd(it)
                H1Writer.writeLastChunk(fields(FieldNames.of("x-sum") to "ok"), it)
            }
        assertEquals("1a\r\nabcdefghijklmnopqrstuvwxyz\r\n0\r\nx-sum: ok\r\n\r\n", text)
        assertEquals("content='abcdefghijklmnopqrstuvwxyz' DONE [x-sum=ok] rest=0", feedChunked(bytes(text), intArrayOf()))
    }

    @Test
    fun whatAParserWouldRefuseIsNeverWritten() {
        val bothFramings = fields(FieldNames.Host to "h", FieldNames.ContentLength to "1", FieldNames.TransferEncoding to "chunked")
        assertFailsWith<FramingConflict> {
            H1Writer.write(RequestHead(Method.Post, RequestTarget.Root, HttpVersion.Http11, bothFramings), factory.allocate(256.bytes))
        }
        assertFailsWith<HostRequired> {
            H1Writer.write(RequestHead(Method.Get, RequestTarget.Root, HttpVersion.Http11, Fields.Empty), factory.allocate(256.bytes))
        }
        assertFailsWith<NotHttp1> { H1Writer.write(ResponseHead(Status.Ok, HttpVersion.Http2, Fields.Empty), factory.allocate(256.bytes)) }
        // Response splitting: a value cannot carry a line break, or any control but HTAB.
        val split = assertFailsWith<InvalidSyntax> { FieldList(factory).add(FieldNames.Location, "/a\r\nSet-Cookie: x=y") }
        assertEquals(2, split.offset)
        assertFailsWith<InvalidSyntax> { FieldList(factory).add(FieldName("bad name"), "x") }
        assertFailsWith<InvalidSyntax> { FieldList(factory).add(FieldNames.Host, " leading") }
        assertFailsWith<InvalidSyntax> { RequestTarget("/a b") }
        assertFailsWith<InvalidSyntax> { RequestTarget("/a%2") }
        assertFailsWith<InvalidSyntax> { RequestHead(Method.Get, RequestTarget.Asterisk, HttpVersion.Http11, Fields.Empty) }
    }
}

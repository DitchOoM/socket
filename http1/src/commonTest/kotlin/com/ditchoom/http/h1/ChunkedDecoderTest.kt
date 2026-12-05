package com.ditchoom.http.h1

import com.ditchoom.http.HeadLimits
import com.ditchoom.http.HttpLimit
import kotlin.test.Test
import kotlin.test.assertEquals

class ChunkedDecoderTest {
    private fun decode(text: String) = feedChunked(bytes(text), intArrayOf())

    @Test
    fun chunksThenAnEmptyTrailerSection() {
        assertEquals("content='Wikipedia' DONE  rest=0", decode("4\r\nWiki\r\n5\r\npedia\r\n0\r\n\r\n"))
    }

    @Test
    fun theRestOfTheStreamIsLeftForTheNextMessage() {
        assertEquals("content='abc' DONE  rest=4", decode("3\r\nabc\r\n0\r\n\r\nNEXT"))
    }

    @Test
    fun trailersArriveAsFields() {
        assertEquals(
            "content='abc' DONE [expires=Wed, 21 Oct 2015 07:28:00 GMT][x-checksum=abc123] rest=0",
            decode("3\r\nabc\r\n0\r\nExpires: Wed, 21 Oct 2015 07:28:00 GMT\r\nX-Checksum: abc123\r\n\r\n"),
        )
    }

    @Test
    fun hexSizesLeadingZerosAndExtensionsAreRead() {
        assertEquals(
            "content='0123456789abcdef' DONE  rest=0",
            decode("0000A;name=value;q=\"a \\\"b\\\"; c\"\r\n0123456789\r\n6 ; x\r\nabcdef\r\n000;last\r\n\r\n"),
        )
    }

    @Test
    fun malformedChunkingIsRefused() {
        assertEquals("content='' FAIL InvalidChunkSize rest=11", decode("x\r\na\r\n0\r\n\r\n"))
        assertEquals("content='' FAIL InvalidChunkSize rest=12", decode("\r\n3\r\nabc\r\n\r\n"))
        assertEquals("content='' FAIL InvalidChunkSize rest=8", decode("-1\r\nab\r\n"))
        assertEquals("content='' FAIL InvalidChunkSize rest=21", decode("1000000000000000\r\nX\r\n"))
        assertEquals("content='' FAIL InvalidChunkExtension rest=7", decode("3 \r\nabc"))
        assertEquals("content='abc' FAIL MissingChunkDataEnd rest=4", decode("3\r\nabcX\r\n0"))
        assertEquals("content='abc' FAIL MissingChunkDataEnd rest=4", decode("3\r\nabc\n0\r\n"))
        assertEquals("content='' FAIL BareLf rest=5", decode("3\nabc"))
        assertEquals("content='' FAIL InvalidChunkExtension rest=9", decode("3;\r\nabc\r\n"))
        assertEquals("content='' FAIL InvalidChunkExtension rest=13", decode("3;a=\"b\r\nabc\r\n"))
        assertEquals("content='' FAIL BareCr rest=12", decode("3;a\rb\r\nabc\r\n"))
        assertEquals("content='abc' FAIL ObsFold rest=12", decode("3\r\nabc\r\n0\r\nX: a\r\n b\r\n\r\n"))
    }

    @Test
    fun aChunkLineIsBounded() {
        val long = "1;" + "a".repeat(ChunkedDecoder.MAX_CHUNK_LINE) + "\r\nx\r\n0\r\n\r\n"
        assertEquals("content='' OVER $chunkLine ${ChunkedDecoder.MAX_CHUNK_LINE} rest=${long.length}", decode(long))
        val fits = "1;" + "a".repeat(ChunkedDecoder.MAX_CHUNK_LINE - 4) + "\r\nx\r\n0\r\n\r\n"
        assertEquals("content='x' DONE  rest=0", decode(fits))
    }

    @Test
    fun trailersAreBoundedLikeAHead() {
        val limits = HeadLimits.Default.withMaxFields(1)
        assertEquals(
            "content='' OVER ${HttpLimit.FieldCount} 1 rest=14",
            feedChunked(bytes("0\r\nA: 1\r\nB: 2\r\n\r\n"), intArrayOf(), limits),
        )
    }

    @Test
    fun everyBodyDecodesTheSameAtEveryCut() {
        for (text in listOf(
            "4\r\nWiki\r\n5\r\npedia\r\n0\r\n\r\n",
            "3\r\nabc\r\n0\r\nExpires: x\r\nX-Checksum: abc123\r\n\r\nNEXT",
            "a;n=\"v;\\\"\"\r\n0123456789\r\n0\r\n\r\n",
            "3\r\nabcX\r\n0",
            "3\r\nabc\r\n0\r\nX: a\r\n b\r\n\r\n",
        )) {
            assertSameAtEveryCut(bytes(text)) { d, cuts -> feedChunked(d, cuts) }
        }
    }

    private val chunkLine = HttpLimit.ChunkLineBytes
}

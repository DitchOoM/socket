package com.ditchoom.websocket

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.managed
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Limit
import com.ditchoom.sansio.Mark
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class WsDeflateTest {
    private val deflating = WsRequest("example.com", "/").withCompression(PerMessageDeflate.Default)

    /** What a server sends for [text]: raw deflate, sync-flushed, tail stripped (RFC 7692 §7.2.1). */
    private class ServerDeflater {
        private val d = context(BufferFactory.managed()) { newDeflater(6, 15) }

        fun message(bytes: ByteArray): ByteArray {
            val out = Growable(BufferFactory.managed(), 1024, Long.MAX_VALUE)
            check(d.deflate(bytes.buffer(), out, flush = true))
            val all = ByteArray(out.writeAt) { out.buffer[it] }
            check(all.size >= 4 && all.copyOfRange(all.size - 4, all.size).contentEquals(byteArrayOf(0, 0, -1, -1)))
            return all.copyOf(all.size - 4)
        }
    }

    private fun inflateAll(
        inflater: WsInflater,
        payload: ByteArray,
    ): ByteArray {
        val out = Growable(BufferFactory.managed(), 1024, Long.MAX_VALUE)
        assertEquals(WsInflater.INFLATED, inflater.inflate((payload + byteArrayOf(0, 0, -1, -1)).buffer(), out))
        return ByteArray(out.writeAt) { out.buffer[it] }
    }

    @Test
    fun offerIsInTheRequest() {
        val req = Rig(deflating).requestText().lowercase()
        assertTrue("sec-websocket-extensions: permessage-deflate" in req, req)
        assertTrue("client_max_window_bits" in req, req)
    }

    @Test
    fun compressedMessagesArriveInflatedAcrossTheSharedContext() {
        val rig = Rig(deflating).open("Sec-WebSocket-Extensions: permessage-deflate\r\n")
        val server = ServerDeflater()
        val text = "hello hello hello hello ".repeat(40)
        rig.feed(serverFrame(1, server.message(text.encodeToByteArray()), rsv1 = true))
        rig.feed(serverFrame(1, server.message(text.encodeToByteArray()), rsv1 = true))
        assertEquals(listOf(text, text), rig.above.messages.map { it.second })
    }

    @Test
    fun compressedMessageSplitAcrossFragmentsAndReads() {
        val rig = Rig(deflating).open("Sec-WebSocket-Extensions: permessage-deflate\r\n")
        val text = (0 until 5000).joinToString(",")
        val z = ServerDeflater().message(text.encodeToByteArray())
        val half = z.size / 2
        val bytes = serverFrame(1, z.copyOf(half), fin = false, rsv1 = true) + serverFrame(0, z.copyOfRange(half, z.size))
        bytes.toList().chunked(7).forEach { rig.feed(it.toByteArray()) }
        assertEquals(listOf(text), rig.above.messages.map { it.second })
    }

    @Test
    fun compressedTextIsCheckedAfterInflateAndSplitCharactersAreCarriedAcrossFragments() {
        val text = "\u65E5\u672C\u8A9E \u00E9 \uD83D\uDE00 ".repeat(50)
        val z = ServerDeflater().message(text.encodeToByteArray())
        for (cut in listOf(1, 2, 3, z.size / 3, z.size / 2, z.size - 1)) {
            val rig = Rig(deflating).open("Sec-WebSocket-Extensions: permessage-deflate\r\n")
            rig.feed(serverFrame(1, z.copyOf(cut), fin = false, rsv1 = true) + serverFrame(0, z.copyOfRange(cut, z.size)))
            assertEquals(listOf(text), rig.above.messages.map { it.second }, "cut at $cut")
        }
    }

    @Test
    fun compressedTextThatInflatesToInvalidUtf8Is1007AndDeliversNothing() {
        val rig = Rig(deflating).open("Sec-WebSocket-Extensions: permessage-deflate\r\n")
        val bad = "ok ".encodeToByteArray() + byteArrayOf(0xC3.toByte(), 0x28) + "tail".encodeToByteArray()
        rig.feed(serverFrame(1, ServerDeflater().message(bad), rsv1 = true))
        assertTrue(rig.above.messages.isEmpty(), "delivered ${rig.above.messages}")
        assertContentEquals(closePayload(1007), rig.frames().single().payload)
        rig.h.lose()
        assertEquals<Any>(WsViolation.InvalidUtf8, rig.above.ends.single())
    }

    @Test
    fun compressedTextCutInsideACharacterByTheMessageEndIs1007() {
        val rig = Rig(deflating).open("Sec-WebSocket-Extensions: permessage-deflate\r\n")
        rig.feed(serverFrame(1, ServerDeflater().message("a".encodeToByteArray() + byteArrayOf(0xE2.toByte(), 0x82.toByte())), rsv1 = true))
        assertTrue(rig.above.messages.isEmpty())
        assertContentEquals(closePayload(1007), rig.frames().single().payload)
    }

    @Test
    fun twoCompressedTextMessagesInARowAreEachCheckedFromAFreshState() {
        // Each message is proved on its own: the checker state of the first must not leak into the second.
        val rig = Rig(deflating).open("Sec-WebSocket-Extensions: permessage-deflate\r\n")
        val server = ServerDeflater()
        rig.feed(serverFrame(1, server.message("ab".encodeToByteArray()), rsv1 = true))
        rig.feed(serverFrame(1, server.message("\u20AC".encodeToByteArray()), rsv1 = true))
        assertEquals(listOf("ab", "\u20AC"), rig.above.messages.map { it.second })
    }

    @Test
    fun sendsAreCompressedAndInflateBack() {
        val rig = Rig(deflating).open("Sec-WebSocket-Extensions: permessage-deflate\r\n")
        val inflater = context(BufferFactory.managed()) { newInflater() }
        val body = "abcabcabcabc".repeat(100).encodeToByteArray()
        repeat(3) {
            rig.above.sends += body to Mark.EndOfMessage
            rig.h.flush()
            val frame = rig.frames().single()
            assertTrue(frame.rsv1)
            assertTrue(frame.payload.size < body.size / 4, "${frame.payload.size}")
            assertContentEquals(body, inflateAll(inflater, frame.payload))
        }
    }

    @Test
    fun emptyCompressedMessage() {
        val rig = Rig(deflating).open("Sec-WebSocket-Extensions: permessage-deflate\r\n")
        rig.feed(serverFrame(2, byteArrayOf(0), rsv1 = true))
        assertEquals(listOf(0), rig.above.messageBytes.map { it.size })
        rig.above.sends += ByteArray(0) to Mark.EndOfMessage
        rig.h.flush()
        val frame = rig.frames().single()
        assertTrue(frame.rsv1)
        assertContentEquals(ByteArray(0), inflateAll(context(BufferFactory.managed()) { newInflater() }, frame.payload))
    }

    /** B4: the old client handed a frame it could not inflate up as data. */
    @Test
    fun b4CorruptCompressedFrameFailsWith1007AndDeliversNothing() {
        val rig = Rig(deflating).open("Sec-WebSocket-Extensions: permessage-deflate\r\n")
        rig.feed(serverFrame(2, byteArrayOf(-1, -1, -1, -1, 1, 2, 3), rsv1 = true))
        assertTrue(rig.above.messageBytes.isEmpty(), "delivered ${rig.above.messageBytes.map { it.size }}")
        assertContentEquals(closePayload(1007), rig.frames().single().payload)
        rig.h.lose()
        val end = rig.above.ends.single()
        assertTrue(end is End.Violated, "$end")
        assertEquals<Any>(WsViolation.InflateFailed, end)
        assertEquals(WsCloseCode.InvalidPayload, end.code)
    }

    @Test
    fun compressionBombStopsAtTheMessageBound() {
        val rig = Rig(deflating, maxMessageBytes = 100_000).open("Sec-WebSocket-Extensions: permessage-deflate\r\n")
        val z = ServerDeflater().message(ByteArray(1_000_000))
        assertTrue(z.size < 10_000)
        rig.feed(serverFrame(2, z, rsv1 = true))
        assertTrue(rig.above.messageBytes.isEmpty())
        assertContentEquals(closePayload(1009), rig.frames().single().payload)
        rig.h.lose()
        val end = rig.above.ends.single()
        assertTrue(end is End.Overrun, "$end")
        assertEquals(Limit.MessageBytes, end.which)
    }

    @Test
    fun rsv1WithoutNegotiationIsAProtocolError() {
        val rig = Rig(deflating).open()
        rig.feed(serverFrame(2, byteArrayOf(0), rsv1 = true))
        assertContentEquals(closePayload(1002), rig.frames().single().payload)
    }

    /** Sends one message after the server answered `client_max_window_bits=[bits]`; the frame the client wrote. */
    private fun sendUnder(bits: Int): ClientFrame {
        val rig = Rig(deflating)
        val req = rig.requestText()
        rig.h.feed(rig.response(req, "Sec-WebSocket-Extensions: permessage-deflate; client_max_window_bits=$bits\r\n"))
        rig.h.room(1 shl 20)
        assertTrue(rig.above.ends.isEmpty(), "${rig.above.ends}")
        rig.above.sends += "abcabcabcabcabcabc".encodeToByteArray() to Mark.EndOfMessage
        rig.h.flush()
        return rig.frames().single()
    }

    /**
     * B5: the old client accepted `client_max_window_bits=8` (and any narrower window on the JVM) and deflated with a
     * 15-bit window anyway, which a server holding only that window cannot inflate. A window narrower than the
     * platform deflates with (zlib: 9, the JDK: 15) means the client sends uncompressed, as RFC 7692 allows.
     */
    @Test
    fun b5WindowNarrowerThanThePlatformsMeansPlain() {
        val eight = sendUnder(8)
        assertFalse(eight.rsv1, "sent compressed with a window the server did not allow")
        assertEquals("abcabcabcabcabcabc", eight.payload.decodeToString())
        assertEquals(narrowestWindow <= 9, sendUnder(9).rsv1)
        val full = sendUnder(15)
        assertTrue(full.rsv1)
        assertContentEquals(
            "abcabcabcabcabcabc".encodeToByteArray(),
            inflateAll(context(BufferFactory.managed()) { newInflater() }, full.payload),
        )
    }

    @Test
    fun serverWindowBits8InflatesFine() {
        val rig = Rig(deflating).open("Sec-WebSocket-Extensions: permessage-deflate; server_max_window_bits=8\r\n")
        rig.feed(serverFrame(1, ServerDeflater().message("x".repeat(500).encodeToByteArray()), rsv1 = true))
        assertEquals(listOf("x".repeat(500)), rig.above.messages.map { it.second })
    }
}

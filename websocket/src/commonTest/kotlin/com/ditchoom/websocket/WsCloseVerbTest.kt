package com.ditchoom.websocket

import com.ditchoom.buffer.KiB
import com.ditchoom.buffer.bytes
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Limit
import com.ditchoom.outcome.PeerReason
import com.ditchoom.sansio.LimitOutOfRange
import com.ditchoom.sansio.Limits
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** The close verb's types (RFC 6455 §5.5.1, §7.4) and the message limit (§7.4.1, §10.4). */
class WsCloseVerbTest {
    private fun sendable(raw: Int): SendableCloseCode =
        when (val made = SendableCloseCode.of(raw)) {
            is SendableCloseCode.Made.Ok -> made.code
            else -> error("$raw was refused: $made")
        }

    @Test
    fun reservedCodesAreRefusedByTheType() {
        for (raw in intArrayOf(1005, 1006, 1015)) {
            val made = SendableCloseCode.of(raw)
            assertIs<SendableCloseCode.Made.Reserved>(made, "$raw")
            assertEquals(raw, made.raw)
        }
    }

    @Test
    fun theSendableRangesAreAccepted() {
        for (raw in listOf(1000, 1001, 1002, 1003, 1007, 1008, 1009, 1010, 1011, 3000, 3999, 4000, 4999)) {
            assertEquals(raw, sendable(raw).raw)
        }
        assertEquals(WsCloseCode.MessageTooBig, SendableCloseCode.MessageTooBig.code)
        assertEquals(WsCloseCode.Private(4001), sendable(4001).code)
    }

    @Test
    fun everyOtherNumberIsRefused() {
        for (raw in intArrayOf(-1, 0, 999, 1004, 1012, 1014, 1016, 2999, 5000, 65535)) {
            assertIs<SendableCloseCode.Made.Unassigned>(SendableCloseCode.of(raw), "$raw")
        }
    }

    @Test
    fun aReasonOf123BytesIsKeptAndOf124Refused() {
        assertIs<CloseReason.Made.Ok>(CloseReason.of("a".repeat(123)))
        val long = CloseReason.of("a".repeat(124))
        assertIs<CloseReason.Made.TooLong>(long)
        assertEquals(124, long.utf8Bytes)
    }

    @Test
    fun theReasonIsMeasuredInUtf8NotCharacters() {
        // 41 euro signs are 123 bytes; 42 are 126, though 42 characters is far under 123.
        assertIs<CloseReason.Made.Ok>(CloseReason.of("\u20AC".repeat(41)))
        assertEquals(126, assertIs<CloseReason.Made.TooLong>(CloseReason.of("\u20AC".repeat(42))).utf8Bytes)
        // 30 emoji (a surrogate pair, 4 bytes each) are 120 bytes; 31 are 124.
        assertIs<CloseReason.Made.Ok>(CloseReason.of("\uD83D\uDE00".repeat(30)))
        assertEquals(124, assertIs<CloseReason.Made.TooLong>(CloseReason.of("\uD83D\uDE00".repeat(31))).utf8Bytes)
        assertIs<CloseReason.Made.Ok>(CloseReason.of(""))
    }

    @Test
    fun ourCloseSendsTheCodeAndReasonThenWaitsForTheEcho() {
        val rig = Rig().open()
        rig.carrier.closeWith(sendable(4001), reasonOf("see you"))
        rig.above.finishOnFlush = true
        rig.h.flush()
        val close = rig.frames().single()
        assertEquals(8, close.opcode)
        assertContentEquals(closePayload(4001, "see you"), close.payload)
        assertTrue(rig.above.ends.isEmpty(), "the link stays up until the peer answers")
        rig.feed(serverFrame(8, closePayload(4001, "see you")))
        rig.h.finish()
        val end = rig.above.ends.single()
        assertTrue(end is End.WeClosed, "$end")
        assertEquals(WsCloseCode.Private(4001), end.code)
    }

    @Test
    fun theWaitForTheEchoIsBoundedByCloseWithin() {
        val rig = Rig().open()
        rig.carrier.closeWith(SendableCloseCode.GoingAway, reasonOf("bye"))
        rig.above.finishOnFlush = true
        rig.h.flush()
        rig.frames()
        rig.h.advance(rig.request.closeWithin.inWholeNanoseconds - 1)
        assertTrue(rig.above.ends.isEmpty(), "still within the bound")
        rig.h.advance(2)
        val end = rig.above.ends.single()
        assertTrue(end is End.Lost, "$end")
        assertEquals(WsLoss.CloseTimedOut, end.why)
    }

    @Test
    fun aPeersCloseIsEchoedWithItsCodeAndTheTypedEndCarriesCodeAndReason() {
        val rig = Rig().open()
        rig.feed(serverFrame(8, closePayload(4000, "come back later")))
        val echo = rig.frames().single()
        assertEquals(8, echo.opcode)
        assertContentEquals(closePayload(4000), echo.payload.copyOf(2))
        rig.h.finish()
        val end = rig.above.ends.single()
        assertTrue(end is End.PeerClosed, "$end")
        assertEquals(WsCloseCode.Private(4000), end.code)
        val reason = end.reason
        assertTrue(reason is PeerReason.Text, "$reason")
        assertEquals("come back later", reason.text)
    }

    @Test
    fun aReservedCodeOnTheWireIsAProtocolError() {
        val rig = Rig().open()
        rig.feed(serverFrame(8, closePayload(1005)))
        assertContentEquals(closePayload(1002), rig.frames().single().payload)
    }

    @Test
    fun theDefaultMessageLimitIs256KiBAndIsAPositiveSize() {
        assertEquals(256.KiB, WebSocket.DefaultLimits.maxMessageBytes)
        assertFailsWith<LimitOutOfRange> { Limits.Default.withMaxMessageBytes(0.bytes) }
    }

    @Test
    fun aMessageAtTheDefaultLimitIsDeliveredAndOneByteMoreClosesWith1009() {
        val limit = WebSocket.DefaultLimits.maxMessageBytes.inWholeBytes
        val within = Rig(maxMessageBytes = limit, holdBound = 1024 * 1024).open()
        within.feed(serverFrame(2, ByteArray(limit.toInt())))
        assertEquals(1, within.above.messageBytes.size)

        val over = Rig(maxMessageBytes = limit, holdBound = 1024 * 1024).open()
        over.feed(serverFrame(2, ByteArray(limit.toInt() + 1)))
        assertTrue(over.above.messageBytes.isEmpty())
        assertContentEquals(closePayload(1009), over.frames().single().payload)
        over.feed(serverFrame(8, closePayload(1009)))
        over.h.finish()
        val end = over.above.ends.single()
        assertTrue(end is End.Overrun, "$end")
        assertEquals(Limit.MessageBytes, end.which)
        assertEquals(limit, end.bound)
    }
}

package com.ditchoom.websocket

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.KiB
import com.ditchoom.buffer.MiB
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.io.message.Boundary
import com.ditchoom.io.message.MessageEnd
import com.ditchoom.io.message.MessageLimit
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Limit
import com.ditchoom.outcome.Outcome
import com.ditchoom.sansio.Limits
import com.ditchoom.sansio.LinkInfo
import com.ditchoom.sansio.testkit.MachineHarness
import com.ditchoom.sansio.testkit.VirtualClock
import com.ditchoom.sansio.testkit.VirtualTransport
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** Memory from the managed factory that counts the bytes it was asked for. */
internal class MeteredMemory : BufferFactory {
    var allocated = 0L
        private set
    override val allocatesNativeMemory: Boolean = false

    override fun allocate(
        size: ByteCount,
        byteOrder: ByteOrder,
    ): PlatformBuffer {
        allocated += size.inWholeBytes
        return BufferFactory.managed().allocate(size, byteOrder)
    }

    @Suppress("NoByteArrayInProd")
    override fun wrap(
        array: ByteArray,
        byteOrder: ByteOrder,
    ): PlatformBuffer = BufferFactory.managed().wrap(array, byteOrder)
}

/** One piece as a read saw it: its bytes copied out, its boundary, and the message's kind. */
private class Seen(
    val bytes: ByteArray,
    val boundary: Boundary,
    val kind: WsKind,
)

/**
 * A message read piece by piece (RFC 6455 §5.4 fragments, §5.5 control frames between them): one [WebSocket] over a scripted link,
 * one thread, the dispatcher forcing the order of parking and waking.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class WsPiecesTest {
    private val request = WsRequest("example.com", "/pieces")
    private val chunk = 16 * 1024

    private class Link(
        val h: MachineHarness,
        val memory: MeteredMemory,
    )

    /** Starts [body] on a connection, answers its upgrade, and runs [drive] on the server's side; closes in order after. */
    private suspend fun TestScope.connected(
        limits: Limits = WebSocket.DefaultLimits,
        pieces: MessageLimit = MessageLimit.Default,
        bound: Int = 256 * 1024,
        request: WsRequest = this@WsPiecesTest.request,
        extra: String = "",
        body: suspend (WebSocket) -> Unit,
        drive: suspend (Link) -> Unit,
    ) {
        val memory = MeteredMemory()
        val transport = VirtualTransport(VirtualClock(), LinkInfo.ByteStream, bound, memory)
        val run = async { WebSocket.connect(transport, request, WsCloseCode.Decoder, limits, pieces) { ws -> body(ws) } }
        val h = transport.open()
        h.feed(switching(h.written(), extra))
        h.room(1 shl 20)
        h.discardOutput()
        try {
            drive(Link(h, memory))
            if (!run.isCompleted) {
                h.room(1 shl 20)
                h.feed(serverFrame(8, closePayload(1000)).buffer())
                h.room(1 shl 20)
                h.finish()
            }
            assertTrue(run.isCompleted, "the connection never ended")
        } finally {
            // A failed assertion must not leave the connection for runTest to wait on.
            if (!run.isCompleted) {
                if (!h.isEnded) h.lose()
                run.cancel()
            }
        }
    }

    private fun limit(size: ByteCount): MessageLimit = assertIs<MessageLimit.Made.Limit>(MessageLimit.of(size)).limit

    private suspend fun ReceivedMessage.pieces(into: MutableList<Seen>): MessageEnd =
        readEach { boundary ->
            val own = ByteArray(remaining)
            for (i in own.indices) own[i] = this[i]
            skip()
            into += Seen(own, boundary, kind)
        }

    // ── RFC 6455 §5.4: boundaries ─────────────────────────────────────────────────────────────────────────────────

    @Test
    fun boundariesAreRightAcrossFragmentsControlFramesAndSplitReads() =
        runTest(UnconfinedTestDispatcher()) {
            val messages = mutableListOf<MutableList<Seen>>()
            val kinds = mutableListOf<WsKind>()
            val ends = mutableListOf<MessageEnd>()
            connected(
                body = { ws ->
                    repeat(4) {
                        ws.receive(MessageLimit.Default) {
                            kinds += kind
                            val pieces = mutableListOf<Seen>()
                            ends += pieces(pieces)
                            messages += pieces
                        }
                    }
                },
                drive = { link ->
                    val h = link.h
                    // Message 1: text in three fragments, a ping between the first two and a pong between the last two, the last
                    // continuation cut in two reads.
                    h.feed(serverFrame(1, "ab".encodeToByteArray(), fin = false).buffer())
                    h.feed(serverFrame(9, "p".encodeToByteArray()).buffer())
                    h.feed(serverFrame(0, "cd".encodeToByteArray(), fin = false).buffer())
                    h.feed(serverFrame(10, "q".encodeToByteArray()).buffer())
                    val last = serverFrame(0, "efgh".encodeToByteArray())
                    h.feed(last.copyOfRange(0, 4).buffer())
                    h.feed(last.copyOfRange(4, last.size).buffer())
                    // Message 2: one binary frame. Message 3: a fragment, an empty non-final fragment, an empty final one.
                    h.feed(serverFrame(2, byteArrayOf(1, 2, 3)).buffer())
                    h.feed(serverFrame(2, byteArrayOf(9), fin = false).buffer())
                    h.feed(serverFrame(0, ByteArray(0), fin = false).buffer())
                    h.feed(serverFrame(0, ByteArray(0)).buffer())
                    // Message 4: the empty message.
                    h.feed(serverFrame(1, ByteArray(0)).buffer())
                    h.room(1 shl 20)
                    val written = parseClientFrames(h.writtenBytes().toBytes())
                    assertEquals(
                        listOf("p"),
                        written.filter { it.opcode == 10 }.map { it.payload.decodeToString() },
                        "the ping was answered once",
                    )
                    assertTrue(written.none { it.opcode == 10 && it.payload.decodeToString() == "q" }, "the peer's pong was not answered")
                },
            )
            assertEquals(listOf(WsKind.Text, WsKind.Binary, WsKind.Binary, WsKind.Text), kinds)
            assertEquals<List<MessageEnd>>(List(4) { MessageEnd.Whole }, ends)
            assertEquals(
                listOf("ab" to Boundary.More, "cd" to Boundary.More, "ef" to Boundary.More, "gh" to Boundary.End),
                messages[0].map { it.bytes.decodeToString() to it.boundary },
            )
            assertEquals(listOf(listOf<Byte>(1, 2, 3) to Boundary.End), messages[1].map { it.bytes.toList() to it.boundary })
            assertEquals(
                listOf(listOf<Byte>(9) to Boundary.More, emptyList<Byte>() to Boundary.End),
                messages[2].map {
                    it.bytes.toList() to
                        it.boundary
                },
            )
            assertEquals(listOf(emptyList<Byte>() to Boundary.End), messages[3].map { it.bytes.toList() to it.boundary })
        }

    // ── bounded memory ───────────────────────────────────────────────────────────────────────────────────────────

    @Test
    fun aTenMiBMessageIsReadPieceByPieceHoldingOnePieceAtATime() =
        runTest(UnconfinedTestDispatcher()) {
            val size = 10 * 1024 * 1024
            val wire = serverFrame(2, ByteArray(size) { (it % 251).toByte() })
            var pieces = 0
            var total = 0L
            var peakKept = 0
            var largest = 0
            var end: MessageEnd? = null
            lateinit var h: MachineHarness
            connected(
                limits = Limits.Default.withMaxMessageBytes(256.KiB),
                pieces = limit(16.MiB),
                bound = 64 * 1024,
                body = { ws ->
                    ws.receive(limit(16.MiB)) {
                        end =
                            readEach { boundary ->
                                val n = remaining
                                val at = total
                                // The payload starts 10 bytes into the stream, so the first piece is that much short of a chunk.
                                assertEquals(((at) % 251).toByte(), this[0], "first byte of piece $pieces")
                                assertEquals((((at + n - 1)) % 251).toByte(), this[n - 1], "last byte of piece $pieces")
                                skip()
                                total += n
                                pieces++
                                largest = maxOf(largest, n)
                                peakKept = maxOf(peakKept, h.keptOutstanding)
                                assertEquals(if (total == size.toLong()) Boundary.End else Boundary.More, boundary)
                            }
                    }
                },
                drive = { link ->
                    h = link.h
                    var at = 0
                    while (at < wire.size) {
                        val to = minOf(wire.size, at + chunk)
                        h.feed(wire.copyOfRange(at, to).buffer())
                        at = to
                    }
                    // What the link held at its high-water mark is one chunk the carrier had not yet offered.
                    assertTrue(h.heldHighWater <= chunk, "link held ${h.heldHighWater} B, a chunk is $chunk")
                    // Memory made for the connection (headers, the assembly buffer, the carrier's) stays far under the message.
                    assertTrue(link.memory.allocated < size / 10, "allocated ${link.memory.allocated} B reading $size")
                },
            )
            assertEquals(MessageEnd.Whole, end)
            assertEquals(size.toLong(), total)
            assertTrue(pieces >= size / chunk, "$pieces pieces")
            assertTrue(largest <= chunk, "a piece was $largest B, a chunk is $chunk")
            assertEquals(1, peakKept, "one piece kept at a time")
        }

    @Test
    fun theLaneHoldsWhileTheReaderHoldsAPieceAndResumesWhenItsBlockEnds() =
        runTest(UnconfinedTestDispatcher()) {
            val gate = CompletableDeferred<Unit>()
            val seen = mutableListOf<Seen>()
            connected(
                body = { ws ->
                    ws.receive(MessageLimit.Default) {
                        var first = true
                        readEach { boundary ->
                            val own = ByteArray(remaining)
                            for (i in own.indices) own[i] = this[i]
                            skip()
                            seen += Seen(own, boundary, WsKind.Binary)
                            if (first) {
                                first = false
                                gate.await()
                            }
                        }
                    }
                },
                drive = { link ->
                    val h = link.h
                    h.feed(serverFrame(2, ByteArray(100) { 1 }, fin = false).buffer())
                    assertEquals(1, h.keptOutstanding)
                    h.feed(serverFrame(0, ByteArray(100) { 2 }, fin = false).buffer())
                    assertTrue(h.held > 100, "the second piece waits at the link, unread, while the first is read: ${h.held} B held")
                    assertEquals(1, h.keptOutstanding, "still one piece kept")
                    assertEquals(1, seen.size)
                    gate.complete(Unit)
                    yield()
                    testScheduler.runCurrent()
                    assertEquals(2, seen.size, "the lane was woken when the first block ended")
                    h.feed(serverFrame(0, ByteArray(100) { 3 }).buffer())
                    assertEquals(listOf(Boundary.More, Boundary.More, Boundary.End), seen.map { it.boundary })
                    assertEquals(listOf<Byte>(1, 2, 3), seen.map { it.bytes[0] })
                    assertEquals(0, h.keptOutstanding, "every piece was given back")
                },
            )
        }

    @Test
    fun anEmptyEndOfMessageWaitsForTheReaderToLetGoOfThePieceBeforeItAndIsThenDelivered() =
        runTest(UnconfinedTestDispatcher()) {
            val gate = CompletableDeferred<Unit>()
            val seen = mutableListOf<Seen>()
            connected(
                body = { ws ->
                    ws.receive(MessageLimit.Default) {
                        var first = true
                        readEach { boundary ->
                            seen += Seen(ByteArray(remaining), boundary, WsKind.Binary)
                            skip()
                            if (first) {
                                first = false
                                gate.await()
                            }
                        }
                    }
                },
                drive = { link ->
                    link.h.feed(serverFrame(2, ByteArray(8), fin = false).buffer())
                    link.h.feed(serverFrame(0, ByteArray(0)).buffer())
                    assertEquals(1, seen.size, "the empty end waits")
                    gate.complete(Unit)
                    yield()
                    testScheduler.runCurrent()
                    assertEquals(listOf(Boundary.More, Boundary.End), seen.map { it.boundary })
                    assertEquals(listOf(8, 0), seen.map { it.bytes.size })
                },
            )
        }

    @Test
    fun aCompressedMessageWaitsForTheReaderAndArrivesInflatedWhole() =
        runTest(UnconfinedTestDispatcher()) {
            val gate = CompletableDeferred<Unit>()
            val seen = mutableListOf<Seen>()
            val server = context(BufferFactory.managed()) { newDeflater(6, 15) }

            fun deflated(text: String): ByteArray {
                val out = Growable(BufferFactory.managed(), 1024, Long.MAX_VALUE)
                check(server.deflate(text.encodeToByteArray().buffer(), out, flush = true))
                return ByteArray(out.writeAt - 4) { out.buffer[it] }
            }
            val text = "the quick brown fox ".repeat(50)
            connected(
                request = request.withCompression(PerMessageDeflate.Default),
                extra = "Sec-WebSocket-Extensions: permessage-deflate\r\n",
                body = { ws ->
                    repeat(2) {
                        ws.receive(MessageLimit.Default) {
                            readEach { boundary ->
                                seen += Seen(readString().encodeToByteArray(), boundary, WsKind.Text)
                                if (seen.size == 1) gate.await()
                            }
                        }
                    }
                },
                drive = { link ->
                    link.h.feed(serverFrame(1, deflated("first"), rsv1 = true).buffer())
                    link.h.feed(serverFrame(1, deflated(text), rsv1 = true).buffer())
                    assertEquals(1, seen.size, "the second message waits while the first is read")
                    gate.complete(Unit)
                    yield()
                    testScheduler.runCurrent()
                    assertEquals(listOf("first", text), seen.map { it.bytes.decodeToString() })
                    assertEquals(listOf(Boundary.End, Boundary.End), seen.map { it.boundary })
                },
            )
            server.close()
        }

    // ── ending ───────────────────────────────────────────────────────────────────────────────────────────────────

    @Test
    fun theLinkLostMidMessageCutsTheReadWithTheTypedEndAndLaterReadsAnswerItToo() =
        runTest(UnconfinedTestDispatcher()) {
            val seen = mutableListOf<Seen>()
            var end: MessageEnd? = null
            var later: Outcome<Unit, Failure>? = null
            connected(
                body = { ws ->
                    ws.receive(MessageLimit.Default) { end = pieces(seen) }
                    later = ws.receive(MessageLimit.Default) { }
                },
                drive = { link ->
                    link.h.feed(serverFrame(2, byteArrayOf(1, 2), fin = false).buffer())
                    link.h.lose()
                },
            )
            val cut = assertIs<MessageEnd.Cut>(end)
            assertIs<End.Lost>(cut.end)
            assertEquals(1, seen.size, "the prefix was seen, and is no message")
            assertEquals(Boundary.More, seen.single().boundary)
            assertEquals(cut.end, later?.fold({ null }, { it }))
        }

    @Test
    fun aReaderCancelledMidMessageLeavesTheNextReadAtTheNextMessage() =
        runTest(UnconfinedTestDispatcher()) {
            val first = mutableListOf<Seen>()
            val second = mutableListOf<Seen>()
            lateinit var h: MachineHarness
            val reading = CompletableDeferred<Unit>()
            connected(
                body = { ws ->
                    val cancelled =
                        async {
                            ws.receive(MessageLimit.Default) {
                                pieces(first)
                            }
                        }
                    reading.await()
                    cancelled.cancel()
                    ws.receive(MessageLimit.Default) { pieces(second) }
                },
                drive = { link ->
                    h = link.h
                    h.feed(serverFrame(2, byteArrayOf(1), fin = false).buffer())
                    assertEquals(1, first.size)
                    // The reader is parked for the rest of the message when it is cancelled.
                    reading.complete(Unit)
                    assertEquals(0, h.keptOutstanding, "the cancelled read gave its piece back")
                    h.feed(serverFrame(0, byteArrayOf(2), fin = false).buffer())
                    h.feed(serverFrame(0, byteArrayOf(3)).buffer())
                    h.feed(serverFrame(1, "next".encodeToByteArray()).buffer())
                    assertEquals(0, h.keptOutstanding)
                },
            )
            assertEquals(listOf(listOf<Byte>(1)), first.map { it.bytes.toList() })
            assertEquals(listOf("next"), second.map { it.bytes.decodeToString() })
        }

    @Test
    fun aMessagePastThePieceLimitCutsTheReadWithOverrunAndClosesWith1009() =
        runTest(UnconfinedTestDispatcher()) {
            var end: MessageEnd? = null
            lateinit var h: MachineHarness
            connected(
                body = { ws ->
                    ws.receive(limit(1.KiB)) { end = readEach { skip() } }
                },
                drive = { link ->
                    h = link.h
                    h.feed(serverFrame(2, ByteArray(600), fin = false).buffer())
                    h.feed(serverFrame(0, ByteArray(600)).buffer())
                    h.room(1 shl 20)
                    val close = parseClientFrames(h.writtenBytes().toBytes()).single()
                    assertEquals(8, close.opcode)
                    assertContentEquals(closePayload(1009), close.payload)
                    h.feed(serverFrame(8, closePayload(1009)).buffer())
                    h.finish()
                },
            )
            val cut = assertIs<MessageEnd.Cut>(end)
            val over = assertIs<End.Overrun>(cut.end)
            assertEquals(Limit.MessageBytes, over.which)
            assertEquals(1024L, over.bound)
        }

    // ── the whole-message read, on top ───────────────────────────────────────────────────────────────────────────

    @Test
    fun theWholeMessageReadStillGivesOneBufferWhetherOrNotTheMessageWasFragmented() =
        runTest(UnconfinedTestDispatcher()) {
            val got = mutableListOf<Pair<WsKind, String>>()
            connected(
                body = { ws ->
                    repeat(3) { ws.read { got += it.kind to it.text() }.fold({}, { error("ended $it") }) }
                },
                drive = { link ->
                    val h = link.h
                    h.feed(serverFrame(1, "whole".encodeToByteArray()).buffer())
                    h.feed(serverFrame(1, "frag".encodeToByteArray(), fin = false).buffer())
                    h.feed(serverFrame(9, ByteArray(0)).buffer())
                    h.feed(serverFrame(0, "men".encodeToByteArray(), fin = false).buffer())
                    h.feed(serverFrame(0, "ted".encodeToByteArray()).buffer())
                    h.feed(serverFrame(1, ByteArray(0)).buffer())
                },
            )
            assertEquals(listOf(WsKind.Text to "whole", WsKind.Text to "fragmented", WsKind.Text to ""), got)
        }

    @Test
    fun aWholeMessagePastTheConnectionLimitStillClosesWith1009WhenOnlyThePieceCeilingIsHigher() =
        runTest(UnconfinedTestDispatcher()) {
            var read: Outcome<Int, Failure>? = null
            connected(
                limits = Limits.Default.withMaxMessageBytes(2.KiB),
                pieces = limit(1.MiB),
                body = { ws -> read = ws.read { it.bytes.remaining() } },
                drive = { link ->
                    val h = link.h
                    repeat(3) { h.feed(serverFrame(if (it == 0) 2 else 0, ByteArray(1024), fin = it == 2).buffer()) }
                    h.room(1 shl 20)
                    assertContentEquals(closePayload(1009), parseClientFrames(h.writtenBytes().toBytes()).single().payload)
                    h.feed(serverFrame(8, closePayload(1009)).buffer())
                    h.finish()
                },
            )
            val over = assertIs<End.Overrun>(read?.fold({ null }, { it }))
            assertEquals(Limit.MessageBytes, over.which)
            assertEquals(2048L, over.bound)
        }

    @Test
    fun aMessageAtTheConnectionLimitInManyPiecesIsAssembledAndOneByteOverIsNot() =
        runTest(UnconfinedTestDispatcher()) {
            var size = -1
            connected(
                limits = Limits.Default.withMaxMessageBytes(4.KiB),
                body = { ws -> ws.read { size = it.bytes.remaining() }.fold({}, { error("$it") }) },
                drive = { link ->
                    repeat(4) { link.h.feed(serverFrame(if (it == 0) 2 else 0, ByteArray(1024), fin = it == 3).buffer()) }
                },
            )
            assertEquals(4096, size)
        }

    // ── lent ─────────────────────────────────────────────────────────────────────────────────────────────────────

    @Test
    fun aPieceKeptPastItsBlockIsRefusedAndCopyKeepsItsBytes() =
        runTest(UnconfinedTestDispatcher()) {
            lateinit var escaped: WsPiece
            lateinit var message: ReceivedMessage
            lateinit var copied: PlatformBuffer
            connected(
                body = { ws ->
                    ws.receive(MessageLimit.Default) {
                        message = this
                        readEach {
                            escaped = this
                            copied = copy()
                        }
                    }
                },
                drive = { link -> link.h.feed(serverFrame(2, byteArrayOf(5, 6, 7)).buffer()) },
            )
            assertFailsWith<WsLentAfterScope> { escaped.remaining }
            assertFailsWith<WsLentAfterScope> { message.kind }
            assertEquals(3, copied.remaining())
            assertEquals(5, copied.readByte())
        }
}

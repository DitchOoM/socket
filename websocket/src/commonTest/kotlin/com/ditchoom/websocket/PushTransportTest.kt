package com.ditchoom.websocket

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Limit
import com.ditchoom.sansio.Inlet
import com.ditchoom.sansio.Limits
import com.ditchoom.sansio.LinkAttempt
import com.ditchoom.sansio.Machine
import com.ditchoom.sansio.MachineFactory
import com.ditchoom.sansio.Mark
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.Next
import com.ditchoom.sansio.Outlet
import com.ditchoom.sansio.Reconnect
import com.ditchoom.sansio.Session
import com.ditchoom.sansio.Want
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/** The push transport over a scripted platform link: the browser's behaviour without a browser. */
@OptIn(ExperimentalCoroutinesApi::class)
class PushTransportTest {
    private class Sent(
        val kind: WsKind,
        val bytes: ByteArray,
    )

    private class FakeLink : PushLink {
        val sent = mutableListOf<Sent>()
        val closes = mutableListOf<Pair<Int, String>>()
        var closedWithoutCode = 0
        var dropped = 0
        override var bufferedAmount: Long = 0

        override fun send(
            kind: WsKind,
            bytes: ReadBuffer,
        ) {
            sent += Sent(kind, bytes.toBytes())
        }

        override fun close(
            code: Int,
            reason: String,
        ) {
            closes += code to reason
        }

        override fun closeWithoutCode() {
            closedWithoutCode++
        }

        override fun drop() {
            dropped++
        }
    }

    private class FakeConnector(
        private val answer: (FakeLink) -> PushOpen = { PushOpen.Up(it) },
    ) : PushConnector {
        val link = FakeLink()
        lateinit var listener: PushListener

        override suspend fun open(listener: PushListener): PushOpen {
            this.listener = listener
            return answer(link)
        }

        fun text(text: String) = listener.message(WsKind.Text, text.encodeToByteArray().buffer())

        fun binary(vararg bytes: Byte) = listener.message(WsKind.Binary, bytes.buffer())
    }

    private val request = WsRequest("example.com", "/echo")

    private fun TestScope.transport(
        connector: PushConnector,
        limits: Limits = Limits.Default,
        request: WsRequest = this@PushTransportTest.request,
    ) = PushTransport(connector, request, WsCloseCode.Decoder, limits, BufferFactory.managed(), clock)

    private fun TestScope.client(
        connector: PushConnector,
        limits: Limits = Limits.Default,
    ) = WsClient(transport(connector, limits), request.closeWithin, limits) { it.raw == 1000 || it.raw in 3000..4999 }

    @Test
    fun textAndBinaryKeepTheirKindInBothDirections() =
        runTest(UnconfinedTestDispatcher()) {
            val connector = FakeConnector()
            client(connector).use { ws ->
                connector.text("hello")
                connector.binary(1, 2, 3)
                assertEquals(WsKind.Text to "hello", ws.read { it.kind to it.text() }.message())
                val bin = ws.read { it.kind to it.bytes.toBytes().toList() }.message()
                assertEquals(WsKind.Binary to listOf<Byte>(1, 2, 3), bin)
                ws.send("out")
                ws.send(byteArrayOf(9, 8).buffer(), WsKind.Binary)
                assertEquals(listOf(WsKind.Text, WsKind.Binary), connector.link.sent.map { it.kind })
                assertEquals(
                    "out",
                    connector.link.sent[0]
                        .bytes
                        .decodeToString(),
                )
                assertContentEquals(byteArrayOf(9, 8), connector.link.sent[1].bytes)
            }
        }

    /** Every buffer the link makes comes from the memory it was built with, and all of it is given back at the end. */
    @Test
    fun theLinkStagesInItsOwnMemoryAndGivesItBack() =
        runTest(UnconfinedTestDispatcher()) {
            val made = mutableListOf<PlatformBuffer>()
            val live = mutableSetOf<PlatformBuffer>()
            val memory =
                object : BufferFactory by BufferFactory.managed() {
                    override fun allocate(
                        size: ByteCount,
                        byteOrder: ByteOrder,
                    ): PlatformBuffer {
                        val inner = BufferFactory.managed().allocate(size, byteOrder)
                        val tracked =
                            object : PlatformBuffer by inner {
                                override fun freeNativeMemory() {
                                    check(live.remove(this)) { "freed twice" }
                                    inner.freeNativeMemory()
                                }
                            }
                        made += tracked
                        live += tracked
                        return tracked
                    }
                }
            val connector = FakeConnector()
            val limits = Limits.Default
            val transport = PushTransport(connector, request, WsCloseCode.Decoder, limits, memory, clock)
            assertTrue(transport.memory === memory)
            WsClient(transport, request.closeWithin, limits) { it.raw == 1000 || it.raw in 3000..4999 }.use { ws ->
                ws.send("out")
                // Past the staging buffer: made whole, from the same memory.
                ws.send(ByteArray(64 * 1024 + 1).buffer(), WsKind.Binary)
            }
            assertTrue(made.isNotEmpty())
            assertEquals(
                emptySet(),
                live,
                "${live.size} of ${made.size} buffers never given back: ${live.map { it.capacity }} of ${made.map { it.capacity }}",
            )
        }

    /** RFC 6455 §8.1 on the push link too: ill-formed text fails the connection with 1007 and nothing of it is delivered. */
    @Test
    fun malformedTextFailsTheConnectionWith1007AndDeliversNothing() =
        runTest(UnconfinedTestDispatcher()) {
            for (bad in listOf(byteArrayOf(0x61, 0xC0.toByte(), 0x80.toByte()), byteArrayOf(0xE6.toByte(), 0x97.toByte()))) {
                val connector = FakeConnector()
                client(connector).use { ws ->
                    connector.listener.message(WsKind.Text, bad.buffer())
                    val end = ws.read { it.text() }.ended()
                    assertEquals<Any>(WsViolation.InvalidUtf8, end)
                    assertEquals(listOf(1007 to ""), connector.link.closes)
                }
            }
        }

    @Test
    fun wellFormedTextCarriesItsOwnProof() =
        runTest(UnconfinedTestDispatcher()) {
            val connector = FakeConnector()
            client(connector).use { ws ->
                connector.text("héllo 日本 😀")
                assertEquals("héllo 日本 😀", ws.read { it.text() }.message())
            }
        }

    @Test
    fun aPeerCloseEndsTheStreamWithItsCodeAndReason() =
        runTest(UnconfinedTestDispatcher()) {
            val connector = FakeConnector()
            client(connector).use { ws ->
                connector.listener.closed(4001, "bye")
                val end = ws.read { it.text() }.ended()
                val closed = assertIs<End.PeerClosed>(end, "$end")
                assertEquals(4001L, closed.code.let { (it as com.ditchoom.outcome.WireCode).wire })
                assertEquals("Text(bye)", closed.reason.toString())
            }
        }

    @Test
    fun ourCloseGoesOutWithCodeAndReasonAndEndsWhenThePlatformReportsIt() =
        runTest(UnconfinedTestDispatcher()) {
            val connector = FakeConnector()
            client(connector).use { ws ->
                var ended: End? = null
                val closing = launch { ended = ws.closeEnd(SendableCloseCode.Normal, "done") }
                assertEquals(listOf(1000 to "done"), connector.link.closes)
                connector.listener.closed(1000, "done")
                closing.join()
                assertIs<End.WeClosed>(ended)
            }
        }

    @Test
    fun aCodeThePlatformCannotSendIsRefusedBeforeAnythingGoesOut() =
        runTest(UnconfinedTestDispatcher()) {
            val connector = FakeConnector()
            client(connector).use { ws ->
                assertIs<WsClose.NotSendableHere>(ws.close(SendableCloseCode.GoingAway, CloseReason.None))
                assertTrue(connector.link.closes.isEmpty())
            }
        }

    @Test
    fun heldBytesPastTheBoundEndTheLinkWithOverrun() =
        runTest(UnconfinedTestDispatcher()) {
            val connector = FakeConnector()
            val limits = Limits.Default.withMaxHeldBytes(100.bytes)
            client(connector, limits).use { ws ->
                connector.listener.message(WsKind.Binary, ByteArray(60).buffer())
                connector.listener.message(WsKind.Binary, ByteArray(60).buffer())
                val got = mutableListOf<Int>()
                val end = ws.readEach { got += it.bytes.remaining() }
                val overrun = assertIs<End.Overrun>(end, "$end")
                assertEquals(Limit.HeldBytes, overrun.which)
                assertEquals(100L, overrun.bound)
                assertEquals(listOf(60), got, "what arrived before the bound is delivered first")
                assertEquals(1, connector.link.closedWithoutCode)
            }
        }

    @Test
    fun aReleasedMessageGivesItsBytesBackToTheBound() =
        runTest(UnconfinedTestDispatcher()) {
            val connector = FakeConnector()
            val limits = Limits.Default.withMaxHeldBytes(100.bytes)
            client(connector, limits).use { ws ->
                repeat(5) {
                    connector.listener.message(WsKind.Binary, ByteArray(60).buffer())
                    assertEquals(60, ws.read { it.bytes.remaining() }.message())
                }
            }
        }

    @Test
    fun aMessageOverTheMessageBoundEndsTheLinkWithOverrun() =
        runTest(UnconfinedTestDispatcher()) {
            val connector = FakeConnector()
            val limits = Limits.Default.withMaxMessageBytes(10.bytes)
            client(connector, limits).use { ws ->
                connector.listener.message(WsKind.Binary, ByteArray(11).buffer())
                val end = ws.read { it.text() }.ended()
                assertEquals(Limit.MessageBytes, assertIs<End.Overrun>(end).which)
            }
        }

    @Test
    fun aServerThatCannotBeReachedIsADialFailure() =
        runTest(UnconfinedTestDispatcher()) {
            val connector = FakeConnector { PushOpen.Refused }
            val packets = Packets(emptyList())
            val session = Session(OneMachine(packets), Limits.Default, Reconnect.Never)
            val closed = session.runOn(transport(connector))
            assertEquals(WsDialFailure.Refused, closed.last)
        }

    // ── a protocol machine stacked directly on the transport ───────────────────────────────────────────────────────

    @Test
    fun aMachineOnTheTransportSendsEachCutAsOneBinaryMessageAndGetsEachMessageWhole() =
        runTest(UnconfinedTestDispatcher()) {
            val connector = FakeConnector()
            val packets = Packets(listOf(byteArrayOf(0x10, 0x01), byteArrayOf(0x20, 0x02, 0x00)))
            val session = Session(OneMachine(packets), Limits.Default, Reconnect.Never)
            val run = launch { session.runOn(transport(connector)) }
            assertEquals(listOf(listOf<Byte>(0x10, 0x01), listOf<Byte>(0x20, 0x02, 0x00)), connector.link.sent.map { it.bytes.toList() })
            assertEquals(listOf(WsKind.Binary, WsKind.Binary), connector.link.sent.map { it.kind })
            connector.binary(0x30, 0x00)
            connector.binary(0x40)
            assertEquals(listOf(listOf<Byte>(0x30, 0x00), listOf<Byte>(0x40)), packets.received.map { it.toList() })
            connector.listener.closed(1000, "")
            run.join()
            assertIs<End.PeerClosed>(packets.ends.single())
        }

    /** RFC 6455 §5.6: a payload can be 0 bytes; an empty text message is delivered, as text, and so is an empty binary one. */
    @Test
    fun anEmptyTextMessageIsDeliveredAsText() =
        runTest(UnconfinedTestDispatcher()) {
            val connector = FakeConnector()
            client(connector).use { ws ->
                connector.text("")
                assertEquals(WsKind.Text to "", ws.read { it.kind to it.text() }.message())
                connector.text("after")
                assertEquals("after", ws.read { it.text() }.message())
            }
        }

    @Test
    fun anEmptyBinaryMessageIsDeliveredAsBinary() =
        runTest(UnconfinedTestDispatcher()) {
            val connector = FakeConnector()
            client(connector).use { ws ->
                connector.binary()
                assertEquals(WsKind.Binary to 0, ws.read { it.kind to it.bytes.remaining() }.message())
                connector.binary(7)
                assertEquals(1, ws.read { it.bytes.remaining() }.message())
            }
        }

    @Test
    fun sendingAnEmptyTextMessageGoesOutAsOneEmptyTextMessage() =
        runTest(UnconfinedTestDispatcher()) {
            val connector = FakeConnector()
            client(connector).use { ws ->
                ws.send("")
                ws.send(ByteArray(0).buffer(), WsKind.Binary)
                assertEquals(listOf(WsKind.Text, WsKind.Binary), connector.link.sent.map { it.kind })
                assertEquals(listOf(0, 0), connector.link.sent.map { it.bytes.size })
            }
        }

    @Test
    fun anEmptyTextMessageIsDeliveredOnTheStandardDispatcher() =
        runTest(timeout = 10.seconds) {
            val connector = FakeConnector()
            client(connector).use { ws ->
                runCurrent()
                connector.text("")
                connector.binary()
                assertEquals(WsKind.Text to "", ws.read { it.kind to it.text() }.message())
                assertEquals(WsKind.Binary to 0, ws.read { it.kind to it.bytes.remaining() }.message())
            }
        }

    @Test
    fun aNonEmptyTextMessageIsDeliveredOnTheStandardDispatcher() =
        runTest(timeout = 10.seconds) {
            val connector = FakeConnector()
            client(connector).use { ws ->
                runCurrent()
                connector.text("x")
                assertEquals(WsKind.Text to "x", ws.read { it.kind to it.text() }.message())
            }
        }

    /** The reader holds one message when the next, empty one arrives: the empty one waits its turn like any other. */
    @Test
    fun anEmptyMessageArrivingWhileTheReaderHoldsTheLastIsNotLost() =
        runTest(UnconfinedTestDispatcher(), timeout = 10.seconds) {
            val connector = FakeConnector()
            client(connector).use { ws ->
                connector.text("first")
                connector.text("")
                connector.binary()
                connector.binary(5)
                assertEquals(WsKind.Text to "first", ws.read { it.kind to it.text() }.message())
                assertEquals(WsKind.Text to "", ws.read { it.kind to it.text() }.message())
                assertEquals(WsKind.Binary to 0, ws.read { it.kind to it.bytes.remaining() }.message())
                assertEquals(WsKind.Binary to 1, ws.read { it.kind to it.bytes.remaining() }.message())
            }
        }
}

/** A machine that writes each queued packet as one marked unit and records each inbound message. */
internal class Packets(
    private val out: List<ByteArray>,
) : Machine {
    val received = mutableListOf<ByteArray>()
    val ends = mutableListOf<com.ditchoom.outcome.Failure>()
    private var next = 0

    override fun onBytes(
        input: Inlet,
        mark: Mark,
        now: Nanos,
    ): Want {
        received += ByteArray(input.bytes.remaining()) { input.bytes.readByte() }
        return Want.More
    }

    override fun onFlush(
        out: Outlet,
        now: Nanos,
    ): Next {
        while (next < this.out.size) {
            this.out[next++].let { b -> out.buffer().writeBytes(b, 0, b.size) }
            out.cut(Mark.EndOfMessage)
        }
        return Next.Idle
    }

    override fun onEnd(
        end: com.ditchoom.outcome.Failure,
        now: Nanos,
    ) {
        ends += end
    }
}

internal class OneMachine(
    private val machine: Machine,
) : MachineFactory {
    override fun machine(
        session: Session,
        link: LinkAttempt,
    ): Machine = machine

    override fun verdict(end: com.ditchoom.outcome.Failure): com.ditchoom.outcome.Failure = end
}

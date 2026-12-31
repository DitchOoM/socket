package com.ditchoom.websocket

import com.ditchoom.buffer.Utf8
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.writeText
import com.ditchoom.io.message.MessageLimit
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import com.ditchoom.sansio.LinkInfo
import com.ditchoom.sansio.testkit.MachineHarness
import com.ditchoom.sansio.testkit.VirtualClock
import com.ditchoom.sansio.testkit.VirtualTransport
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * Text is checked UTF-8 bytes (RFC 6455 §5.6, §8.1): checked once per piece as it arrives, a character split across pieces carried,
 * a String only on request; sent through a writer form or as already-checked bytes. One [WebSocket] over a scripted link.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class WsTextTest {
    private val request = WsRequest("example.com", "/text")

    private suspend fun TestScope.connected(
        request: WsRequest = this@WsTextTest.request,
        sendsAtOnce: Boolean = false,
        body: suspend (WebSocket) -> Unit,
        drive: suspend (MachineHarness) -> Unit,
    ) {
        val transport = VirtualTransport(VirtualClock(), LinkInfo.ByteStream, 256 * 1024, MeteredMemory())
        val run = async { WebSocket.connect(transport, request, WsCloseCode.Decoder, WebSocket.DefaultLimits) { ws -> body(ws) } }
        val h = transport.open()
        h.feed(switching(h.written(), ""))
        h.room(1 shl 20)
        // A body that sends at once has its frames written by now, which the test reads.
        if (!sendsAtOnce) h.discardOutput()
        try {
            drive(h)
            if (!run.isCompleted) {
                h.room(1 shl 20)
                h.feed(serverFrame(8, closePayload(1000)).buffer())
                h.room(1 shl 20)
                h.finish()
            }
            assertTrue(run.isCompleted, "the connection never ended")
        } finally {
            if (!run.isCompleted) {
                if (!h.isEnded) h.lose()
                run.cancel()
            }
        }
    }

    /** Each code point's UTF-8 form, by length: 2 bytes, 3 bytes, 4 bytes. */
    private val characters = listOf("\u00E9", "\u20AC", "\uD83D\uDE00")

    // ── split at every byte boundary ─────────────────────────────────────────────────────────────────────────────

    @Test
    fun aTextMessageSplitAtEveryByteIsTheSameTextWhole() =
        runTest(UnconfinedTestDispatcher()) {
            val cases = characters.flatMap { c -> (1 until "a$c".encodeToByteArray().size + 1).map { c to it } }
            val got = mutableListOf<String>()
            val checked = mutableListOf<WsTextBytes>()
            connected(
                body = { ws ->
                    repeat(cases.size) {
                        ws.read { m ->
                            got += m.text()
                            checked += m.utf8()
                        }
                    }
                },
                drive = { h ->
                    for ((c, cut) in cases) {
                        val bytes = "a${c}z".encodeToByteArray()
                        h.feed(serverFrame(1, bytes.copyOfRange(0, cut), fin = false).buffer())
                        h.feed(serverFrame(0, bytes.copyOfRange(cut, bytes.size)).buffer())
                    }
                },
            )
            assertEquals(cases.map { "a${it.first}z" }, got)
            assertTrue(checked.all { it is WsTextBytes.Checked })
        }

    @Test
    fun theSplitPiecesCarryTheirBytesAndTheMessageEndsOnABoundary() =
        runTest(UnconfinedTestDispatcher()) {
            val cases = characters.flatMap { c -> (1 until c.encodeToByteArray().size).map { c to it } }
            val joined = mutableListOf<List<Byte>>()
            val assurances = mutableListOf<WsTextCheck>()
            connected(
                body = { ws ->
                    repeat(cases.size) {
                        ws.receive(MessageLimit.Default) {
                            val all = mutableListOf<Byte>()
                            assurances += textCheck
                            readEach {
                                for (i in 0 until remaining) all += this[i]
                                skip()
                            }
                            joined += all
                        }
                    }
                },
                drive = { h ->
                    for ((c, cut) in cases) {
                        val bytes = c.encodeToByteArray()
                        h.feed(serverFrame(1, bytes.copyOfRange(0, cut), fin = false).buffer())
                        h.feed(serverFrame(0, bytes.copyOfRange(cut, bytes.size)).buffer())
                    }
                },
            )
            assertEquals(cases.map { it.first.encodeToByteArray().toList() }, joined)
            assertTrue(assurances.all { it === WsTextCheck.Checked })
        }

    @Test
    fun aMessageCutInsideACharacterByTheReadsNotTheFramesIsTheSame() =
        runTest(UnconfinedTestDispatcher()) {
            val text = "h\u00E9llo \u20AC \uD83D\uDE00!"
            val bytes = serverFrame(1, text.encodeToByteArray())
            val got = mutableListOf<String>()
            connected(
                body = { ws -> repeat(bytes.size - 1) { ws.read { m -> got += m.text() } } },
                drive = { h ->
                    for (cut in 1 until bytes.size) {
                        h.feed(bytes.copyOfRange(0, cut).buffer())
                        h.feed(bytes.copyOfRange(cut, bytes.size).buffer())
                    }
                },
            )
            assertEquals(List(bytes.size - 1) { text }, got)
        }

    // ── malformed: 1007 ──────────────────────────────────────────────────────────────────────────────────────────

    private fun hex(vararg b: Int): ByteArray = ByteArray(b.size) { b[it].toByte() }

    private suspend fun TestScope.refused(frames: List<ByteArray>) {
        var outcome: Outcome<String, Failure>? = null
        connected(
            body = { ws -> outcome = ws.read { it.text() } },
            drive = { h ->
                for (f in frames) h.feed(f.buffer())
                h.room(1 shl 20)
                val close = parseClientFrames(h.writtenBytes().toBytes()).single { it.opcode == 8 }
                assertContentEquals(closePayload(1007), close.payload, "RFC 6455 §8.1: fail the connection with 1007")
                h.feed(serverFrame(8, closePayload(1007)).buffer())
                h.finish()
            },
        )
        assertTrue(outcome?.fold({ false }, { true }) == true, "the bad text was never delivered")
    }

    @Test
    fun malformedInTheMiddleOfAMessageIs1007() =
        runTest(UnconfinedTestDispatcher()) {
            refused(listOf(serverFrame(1, "ok ".encodeToByteArray() + hex(0xC3, 0x28) + "tail".encodeToByteArray())))
        }

    @Test
    fun malformedInALaterFragmentIs1007() =
        runTest(UnconfinedTestDispatcher()) {
            // A lead byte ends the first fragment and the continuation is not a continuation byte.
            refused(listOf(serverFrame(1, hex(0x61, 0xE2, 0x82), fin = false), serverFrame(0, hex(0x28), fin = true)))
        }

    @Test
    fun aMessageThatEndsInsideACharacterIs1007() =
        runTest(UnconfinedTestDispatcher()) {
            refused(listOf(serverFrame(1, hex(0x61, 0xE2, 0x82))))
        }

    @Test
    fun aCharacterOpenAtTheEndOfAFragmentButNeverFinishedIs1007() =
        runTest(UnconfinedTestDispatcher()) {
            refused(listOf(serverFrame(1, hex(0x61, 0xF0, 0x9F), fin = false), serverFrame(0, ByteArray(0))))
        }

    @Test
    fun anOverlongEncodingIs1007() =
        runTest(UnconfinedTestDispatcher()) {
            refused(listOf(serverFrame(1, hex(0xC0, 0x80))))
        }

    @Test
    fun aThreeByteOverlongIs1007() =
        runTest(UnconfinedTestDispatcher()) {
            refused(listOf(serverFrame(1, hex(0xE0, 0x80, 0x80))))
        }

    @Test
    fun aSurrogateIs1007() =
        runTest(UnconfinedTestDispatcher()) {
            refused(listOf(serverFrame(1, hex(0xED, 0xA0, 0x80))))
        }

    @Test
    fun aCodePointPastU10FFFFIs1007() =
        runTest(UnconfinedTestDispatcher()) {
            refused(listOf(serverFrame(1, hex(0xF4, 0x90, 0x80, 0x80))))
        }

    @Test
    fun aByteThatIsNeverUtf8Is1007() =
        runTest(UnconfinedTestDispatcher()) {
            refused(listOf(serverFrame(1, hex(0xFF))))
        }

    // ── empty messages (RFC 6455 §5.6: a payload can be 0 bytes) ────────────────────────────────────────────────

    private suspend fun TestScope.delivers(
        frames: List<ByteArray>,
        expected: List<Pair<WsKind, List<Byte>>>,
    ) {
        val got = mutableListOf<Pair<WsKind, List<Byte>>>()
        connected(
            body = { ws -> repeat(expected.size) { ws.read { got += it.kind to it.bytes.toBytes().toList() } } },
            drive = { h -> for (f in frames) h.feed(f.buffer()) },
        )
        assertEquals(expected, got)
    }

    @Test
    fun anEmptyTextMessageIsDeliveredAsText() =
        runTest(UnconfinedTestDispatcher()) {
            delivers(listOf(serverFrame(1, ByteArray(0))), listOf(WsKind.Text to emptyList()))
        }

    @Test
    fun anEmptyBinaryMessageIsDeliveredAsBinary() =
        runTest(UnconfinedTestDispatcher()) {
            delivers(listOf(serverFrame(2, ByteArray(0))), listOf(WsKind.Binary to emptyList()))
        }

    @Test
    fun anEmptyFinalFragmentAfterNonEmptyTextFragmentsEndsTheMessage() =
        runTest(UnconfinedTestDispatcher()) {
            val ab = "ab".encodeToByteArray()
            delivers(
                listOf(serverFrame(1, ab, fin = false), serverFrame(0, "c".encodeToByteArray(), fin = false), serverFrame(0, ByteArray(0))),
                listOf(WsKind.Text to "abc".encodeToByteArray().toList()),
            )
        }

    @Test
    fun anEmptyFinalFragmentAfterNonEmptyBinaryFragmentsEndsTheMessage() =
        runTest(UnconfinedTestDispatcher()) {
            delivers(
                listOf(serverFrame(2, byteArrayOf(1, 2), fin = false), serverFrame(0, ByteArray(0))),
                listOf(WsKind.Binary to listOf<Byte>(1, 2)),
            )
        }

    @Test
    fun anEmptyFirstTextFragmentThenTheRestIsOneMessage() =
        runTest(UnconfinedTestDispatcher()) {
            delivers(
                listOf(serverFrame(1, ByteArray(0), fin = false), serverFrame(0, "hi".encodeToByteArray())),
                listOf(WsKind.Text to "hi".encodeToByteArray().toList()),
            )
        }

    @Test
    fun emptyMessagesBetweenOthersKeepTheirOrder() =
        runTest(UnconfinedTestDispatcher()) {
            delivers(
                listOf(
                    serverFrame(1, "a".encodeToByteArray()),
                    serverFrame(1, ByteArray(0)),
                    serverFrame(2, ByteArray(0)),
                    serverFrame(1, "b".encodeToByteArray()),
                ),
                listOf(
                    WsKind.Text to listOf('a'.code.toByte()),
                    WsKind.Text to emptyList(),
                    WsKind.Binary to emptyList(),
                    WsKind.Text to listOf('b'.code.toByte()),
                ),
            )
        }

    @Test
    fun anEmptyTextAndAnEmptyBinaryMessageAreSentAsOneEmptyFrameEach() =
        runTest(UnconfinedTestDispatcher()) {
            connected(
                sendsAtOnce = true,
                body = { ws ->
                    ws.send("")
                    ws.send(ByteArray(0).buffer(), WsKind.Binary)
                    ws.read { }
                },
                drive = { h ->
                    h.room(1 shl 20)
                    val frames = parseClientFrames(h.writtenBytes().toBytes()).filter { it.opcode == 1 || it.opcode == 2 }
                    assertEquals(listOf(1, 2), frames.map { it.opcode })
                    assertTrue(frames.all { it.fin && it.masked && it.payload.isEmpty() })
                    h.feed(serverFrame(1, ByteArray(0)).buffer())
                },
            )
        }

    @Test
    fun emptyMessagesArrivingTogetherAreAllDelivered() =
        runTest(UnconfinedTestDispatcher()) {
            delivers(
                listOf(
                    serverFrame(1, ByteArray(0)),
                    serverFrame(2, ByteArray(0)),
                    serverFrame(1, ByteArray(0)),
                    serverFrame(2, byteArrayOf(3)),
                ),
                listOf(
                    WsKind.Text to emptyList(),
                    WsKind.Binary to emptyList(),
                    WsKind.Text to emptyList(),
                    WsKind.Binary to listOf<Byte>(3),
                ),
            )
        }

    // ── control frames between fragments ────────────────────────────────────────────────────────────────────────

    @Test
    fun controlFramesBetweenTextFragmentsDoNotDisturbACharacterSplitAcrossThem() =
        runTest(UnconfinedTestDispatcher()) {
            val euro = "\u20AC".encodeToByteArray()
            var text = ""
            connected(
                body = { ws -> ws.read { text = it.text() } },
                drive = { h ->
                    h.feed(serverFrame(1, euro.copyOfRange(0, 1), fin = false).buffer())
                    h.feed(serverFrame(9, "p".encodeToByteArray()).buffer())
                    h.feed(serverFrame(0, euro.copyOfRange(1, 2), fin = false).buffer())
                    h.feed(serverFrame(10, "q".encodeToByteArray()).buffer())
                    h.feed(serverFrame(0, euro.copyOfRange(2, 3) + "!".encodeToByteArray()).buffer())
                    h.room(1 shl 20)
                    val pongs = parseClientFrames(h.writtenBytes().toBytes()).filter { it.opcode == 10 }
                    assertEquals(listOf("p"), pongs.map { it.payload.decodeToString() })
                },
            )
            assertEquals("\u20AC!", text)
        }

    @Test
    fun controlFramesBetweenFragmentsDoNotHideAMalformedLaterFragment() =
        runTest(UnconfinedTestDispatcher()) {
            refused(
                listOf(
                    serverFrame(1, hex(0xE2), fin = false),
                    serverFrame(9, ByteArray(0)),
                    serverFrame(0, hex(0x41), fin = true),
                ),
            )
        }

    // ── the type that says it was checked ───────────────────────────────────────────────────────────────────────

    @Test
    fun aTextMessageIsCheckedBytesAndABinaryOneIsNot() =
        runTest(UnconfinedTestDispatcher()) {
            val seen = mutableListOf<WsTextBytes>()
            val texts = mutableListOf<String>()
            connected(
                body = { ws ->
                    repeat(2) {
                        ws.read { m ->
                            val u = m.utf8()
                            seen += u
                            if (u is WsTextBytes.Checked) texts += u.utf8.text()
                        }
                    }
                },
                drive = { h ->
                    h.feed(serverFrame(1, "h\u00E9llo".encodeToByteArray()).buffer())
                    h.feed(serverFrame(2, "h\u00E9llo".encodeToByteArray()).buffer())
                },
            )
            assertIs<WsTextBytes.Checked>(seen[0])
            assertIs<WsTextBytes.Unchecked>(seen[1])
            assertEquals(listOf("h\u00E9llo"), texts)
        }

    @Test
    fun aToleratedCheckClaimsNothing() =
        runTest(UnconfinedTestDispatcher()) {
            var seen: WsTextBytes? = null
            var check: WsTextCheck? = null
            connected(
                request = request.tolerate(WsViolation.InvalidUtf8),
                body = { ws ->
                    ws.receive(MessageLimit.Default) {
                        check = textCheck
                        readEach { skip() }
                    }
                    ws.read { seen = it.utf8() }
                },
                drive = { h ->
                    h.feed(serverFrame(1, hex(0xC3, 0x28)).buffer())
                    h.feed(serverFrame(1, hex(0xC3, 0x28)).buffer())
                },
            )
            assertEquals(WsTextCheck.Tolerated, check)
            assertIs<WsTextBytes.Unchecked>(seen)
        }

    // ── sending ─────────────────────────────────────────────────────────────────────────────────────────────────

    @Test
    fun theWriterFormMakesTheSameBytesAsAStringAndIsOneTextFrame() =
        runTest(UnconfinedTestDispatcher()) {
            val text = "h\u00E9llo \u20AC \uD83D\uDE00 world"
            val outcomes = mutableListOf<Outcome<Unit, Failure>>()
            connected(
                sendsAtOnce = true,
                body = { ws ->
                    outcomes += ws.send(text)
                    outcomes += ws.sendText(text.length.times(3).bytes) { it.writeText(text, Utf8.Strict) }
                    ws.read { }
                },
                drive = { h ->
                    h.room(1 shl 20)
                    val frames = parseClientFrames(h.writtenBytes().toBytes()).filter { it.opcode == 1 }
                    assertEquals(2, frames.size)
                    assertContentEquals(frames[0].payload, frames[1].payload)
                    assertContentEquals(text.encodeToByteArray(), frames[1].payload)
                    assertTrue(frames.all { it.fin && it.masked })
                    h.feed(serverFrame(1, ByteArray(0)).buffer())
                },
            )
            assertTrue(outcomes.all { it == Outcome.Ok })
        }

    @Test
    fun alreadyCheckedBytesAreSentAsTextWithoutASecondCheck() =
        runTest(UnconfinedTestDispatcher()) {
            val text = "caf\u00E9 \u20AC"
            val source = text.encodeToByteArray().buffer()
            val checked = assertIs<Utf8Made.Checked>(Utf8Bytes.check(source)).utf8
            assertEquals(text, checked.text())
            var outcome: Outcome<Unit, Failure>? = null
            connected(
                sendsAtOnce = true,
                body = { ws ->
                    outcome = ws.send(checked)
                    ws.read { }
                },
                drive = { h ->
                    h.room(1 shl 20)
                    val frame = parseClientFrames(h.writtenBytes().toBytes()).single { it.opcode == 1 }
                    assertContentEquals(text.encodeToByteArray(), frame.payload)
                    h.feed(serverFrame(1, ByteArray(0)).buffer())
                },
            )
            assertEquals(Outcome.Ok, outcome)
        }

    @Test
    fun textThatIsNotUtf8IsRefusedBeforeItIsSent() =
        runTest(UnconfinedTestDispatcher()) {
            var raw: Outcome<Unit, Failure>? = null
            var writer: Outcome<Unit, Failure>? = null
            connected(
                sendsAtOnce = true,
                body = { ws ->
                    raw = ws.send(hex(0x61, 0xC3, 0x28).buffer(), WsKind.Text)
                    writer =
                        ws.sendText(8.bytes) {
                            it.writeByte(0x61)
                            it.writeByte(0xE2.toByte())
                            it.writeByte(0x82.toByte())
                        }
                    ws.read { }
                },
                drive = { h ->
                    h.room(1 shl 20)
                    assertTrue(parseClientFrames(h.writtenBytes().toBytes()).none { it.opcode == 1 }, "nothing went out")
                    h.feed(serverFrame(1, ByteArray(0)).buffer())
                },
            )
            assertEquals(1, assertIs<WsTextRefused.Malformed>(raw?.fold({ null }, { it })).at)
            assertEquals(
                1,
                assertIs<WsTextRefused.Malformed>(
                    writer?.fold({
                        null
                    }, { it }),
                ).at,
                "a character cut off by the end starts at its lead byte",
            )
        }
}

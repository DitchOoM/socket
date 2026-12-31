package com.ditchoom.http.h3

import com.ditchoom.buffer.Default
import com.ditchoom.buffer.MiB
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.readText
import com.ditchoom.http.Authority
import com.ditchoom.http.Method
import com.ditchoom.http.RequestTarget
import com.ditchoom.http.Status
import com.ditchoom.http.h3.client.Http3Connection
import com.ditchoom.http.h3.client.Http3Request
import com.ditchoom.http.h3.server.Http3ServerConnection
import com.ditchoom.io.retainAll
import com.ditchoom.leakkit.leaked
import com.ditchoom.outcome.orReturn
import com.ditchoom.quic.QuicIncomingStream
import com.ditchoom.testkit.flight.recordedTest
import com.ditchoom.testshared.FixtureBuffers
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.flow
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * RFC 9204 §2.1.2 / §4.4.2 over real streams: a section waiting for the encoder stream is not left waiting when the stream
 * is reset or the connection ends, the wait leaves the stream's bytes where they were, and the peer's encoder is told the
 * section is cancelled.
 */
class Http3BlockedSectionTests {
    /** wasm's linear memory is not garbage collected: the buffers the fixtures took go back when each test is over. */
    @AfterTest
    fun giveBackFixtureBuffers() = FixtureBuffers.releaseAll()

    private fun encoderBytes(instruction: QpackEncoderInstruction): List<Int> {
        val buf = FixtureBuffers.allocate(256.bytes)
        QpackEncoderInstructionCodec.encode(buf, instruction)
        buf.resetForRead()
        return H3Wire.ints(buf)
    }

    /** HEADERS whose one field is dynamic entry 0, which the peer's encoder stream has yet to insert (Required Insert Count 1). */
    private fun blockedHeaders(): List<Int> {
        val section: PlatformBuffer = FixtureBuffers.allocate(32.bytes)
        HandwrittenQpack.prefix(section, 1, 0)
        HandwrittenQpack.integer(section, 0, prefixBits = 4, flags = 0x10) // post-base index 0
        section.resetForRead()
        return H3Wire.frame(Http3Frame.Headers(section))
    }

    private fun decoderInstructions(written: List<Int>): List<QpackDecoderInstruction> {
        val buf = FixtureBuffers.allocate((written.size.coerceAtLeast(1)).bytes)
        for (b in written.drop(1)) buf.writeByte(b.toByte())
        buf.resetForRead()
        return buildList { while (buf.remaining() > 0) add(QpackDecoderInstructionCodec.decode(buf)) }
    }

    private val get = Http3Request(method = Method.Get, authority = Authority("h.test"), path = RequestTarget("/"))

    private fun peerEncoder(
        silence: kotlin.time.Duration,
        afterSilence: List<Int>,
    ): QuicIncomingStream =
        peerStream(
            7,
            SilentThenSpeakingStream(
                first = listOf(Http3StreamType.QPACK_ENCODER.toInt()) + encoderBytes(QpackEncoderInstruction.SetCapacity(4096)),
                silence = silence,
                afterSilence = afterSilence,
                stayOpenFor = 30.seconds,
            ),
        )

    private suspend fun <T> client(
        response: ScriptedPeer,
        incoming: List<QuicIncomingStream>,
        liveFor: kotlin.time.Duration,
        decoderSink: ScriptedPeer = ScriptedPeer(emptyList()),
        config: TransportConfig = TransportConfig.Default,
        block: suspend (Http3Connection) -> T,
    ): T =
        coroutineScope {
            val sinks =
                ArrayDeque<com.ditchoom.quic.QuicSendStream>(
                    listOf(FakeSend(2, ScriptedPeer(emptyList())), FakeSend(6, ScriptedPeer(emptyList())), FakeSend(10, decoderSink)),
                )
            val peers =
                flow {
                    for (s in incoming) emit(s)
                    delay(liveFor)
                }
            val scope = FakeQuicConnection(sinks, incoming = peers, bidi = ArrayDeque(listOf(FakeStream(0, response))))
            block(bootstrapClient(this, scope, config))
        }

    @Test
    fun aResponseWaitingForTheEncoderStreamEndsWhenThePeerResetsIt() =
        recordedTest {
            val decoderSink = ScriptedPeer(emptyList())
            val response = ScriptedPeer(listOf(blockedHeaders()), PeerEnd.Reset(0x10c))
            val failure =
                client(
                    response,
                    listOf(peerEncoder(silence = 10.seconds, afterSilence = emptyList())),
                    liveFor = 5.seconds,
                    decoderSink = decoderSink,
                ) { c ->
                    assertFailsWith<Http3StreamException> { c.request(get) }
                }
            assertEquals(Http3Violation.StreamResetByPeer(0x10c), failure.violation)
            assertTrue(
                QpackDecoderInstruction.StreamCancellation(
                    com.ditchoom.http.h3
                        .Http3StreamId(0),
                ) in
                    decoderInstructions(decoderSink.written),
                "the encoder is told the stream's section is abandoned (RFC 9204 §4.4.2)",
            )
        }

    @Test
    fun aSectionWaitingForTheEncoderStreamIsToldAsHeadersBlockedAtItsStream() =
        recordedTest {
            val told = ToldFacts()
            val response = ScriptedPeer(listOf(blockedHeaders()), PeerEnd.Reset(0x10c))
            client(
                response,
                listOf(peerEncoder(silence = 10.seconds, afterSilence = emptyList())),
                liveFor = 5.seconds,
                config = told.config,
            ) { c ->
                assertFailsWith<Http3StreamException> { c.request(get) }
            }
            val fact = told.next<HeadersBlocked>()
            assertEquals(1L, fact.requiredInsertCount)
            assertIs<com.ditchoom.sansio.Where.Stream>(fact.at)
            assertEquals(com.ditchoom.sansio.Level.Info, fact.level)
        }

    @Test
    fun aResponseWaitingForTheEncoderStreamEndsWhenTheConnectionDoes() =
        recordedTest {
            // The response never finishes and the encoder never inserts; the connection ends after 2 s.
            val response = StalledStream(prefix = blockedHeaders())
            val failure =
                coroutineScope {
                    val sinks =
                        ArrayDeque<com.ditchoom.quic.QuicSendStream>(
                            listOf(
                                FakeSend(2, ScriptedPeer(emptyList())),
                                FakeSend(6, ScriptedPeer(emptyList())),
                                FakeSend(10, ScriptedPeer(emptyList())),
                            ),
                        )
                    val peers = flow<QuicIncomingStream> { delay(2.seconds) }
                    val scope = FakeQuicConnection(sinks, incoming = peers, bidi = ArrayDeque(listOf(FakeStream(0, response))))
                    val c = bootstrapClient(this, scope, TransportConfig.Default.leaked())
                    assertFailsWith<Http3TransportException> { c.request(get) }
                }
            assertIs<Http3TransportFailure.Gone.ConnectionEnded>(failure.failure)
        }

    @Test
    fun theWatchLeavesTheStreamsBytesForTheBodyThatFollows() =
        recordedTest {
            // HEADERS (waiting), then the whole body and the FIN are already in; the insert arrives 1 s later.
            val insert = encoderBytes(QpackEncoderInstruction.InsertWithLiteralName(":status", "200"))
            val response = ScriptedPeer(listOf(blockedHeaders() + H3Wire.data("hello")))
            val body =
                client(response, listOf(peerEncoder(silence = 1.seconds, afterSilence = insert)), liveFor = 5.seconds) { c ->
                    val r = c.request(get)
                    assertEquals(200, r.status.code)
                    val b =
                        r.body
                            .retainAll(64.MiB)
                            .orReturn { throw AssertionError("body: $it") }
                            .use { it.contiguous() }
                    b.readText(b.remaining()).also { r.close() }
                }
            assertEquals("hello", body)
        }

    /**
     * The wait read the peer's FIN with the body behind it still unread, which is no end of reading: a caller that closes the
     * response without it stops the stream, which lets the kept bytes go, and the encoder is told that no later section is read.
     */
    @Test
    fun aResponseClosedUnreadAfterItsWaitStopsTheStreamAndCancels() =
        recordedTest {
            val insert = encoderBytes(QpackEncoderInstruction.InsertWithLiteralName(":status", "200"))
            val response = ScriptedPeer(listOf(blockedHeaders() + H3Wire.data("hello") + H3Wire.headers("x-trailer" to "1")))
            val decoderSink = ScriptedPeer(emptyList())
            client(
                response,
                listOf(peerEncoder(silence = 1.seconds, afterSilence = insert)),
                liveFor = 5.seconds,
                decoderSink = decoderSink,
            ) { c -> c.request(get).close() }
            assertTrue(response.finDelivered, "the wait saw the FIN")
            assertEquals(Http3ErrorCode.REQUEST_CANCELLED, response.stopCode, "the stream was stopped")
            val told = decoderInstructions(decoderSink.written)
            assertEquals(1, told.count { it == QpackDecoderInstruction.StreamCancellation(Http3StreamId(0)) }, "$told")
        }

    /** The same for a reset met with bytes kept: it is told once, and the bytes are let go with the request. */
    @Test
    fun aResponseResetDuringItsWaitLetsGoOfTheBytesBehindIt() =
        recordedTest {
            val response = ScriptedPeer(listOf(blockedHeaders() + H3Wire.data("hello")), PeerEnd.Reset(0x10c))
            val decoderSink = ScriptedPeer(emptyList())
            client(
                response,
                listOf(peerEncoder(silence = 10.seconds, afterSilence = emptyList())),
                liveFor = 5.seconds,
                decoderSink = decoderSink,
            ) { c -> assertFailsWith<Http3StreamException> { c.request(get) } }
            assertEquals(Http3ErrorCode.REQUEST_CANCELLED, response.stopCode, "the stream was stopped")
            val told = decoderInstructions(decoderSink.written)
            assertEquals(1, told.count { it == QpackDecoderInstruction.StreamCancellation(Http3StreamId(0)) }, "$told")
        }

    // --- the server role ---------------------------------------------------------------------------------------------

    @Test
    fun aRequestWaitingForTheEncoderStreamEndsWhenThePeerResetsIt_andNeverReachesTheHandler() =
        recordedTest {
            var reached = false
            val request = ScriptedPeer(listOf(blockedHeaders()), PeerEnd.Reset(0x10c))
            coroutineScope {
                val config = TransportConfig.Default.leaked()
                val control =
                    H3Wire.control(
                        2,
                        Http3Setting(Http3SettingId.QPACK_MAX_TABLE_CAPACITY, 4096L),
                        Http3Setting(Http3SettingId.QPACK_BLOCKED_STREAMS, 100L),
                    )
                val encoder = peerStream(6, OpenCriticalStream(listOf(Http3StreamType.QPACK_ENCODER.toInt())))
                val decoder = peerStream(10, OpenCriticalStream(listOf(Http3StreamType.QPACK_DECODER.toInt())))
                val connection =
                    FakeQuicConnection(
                        uniSinks(*serverUniIds),
                        incoming = flow { for (s in listOf(control, encoder, decoder, peerStream(0, request))) emit(s) },
                    )
                Http3ServerConnection(this, QuicLink(connection, config), config.inCallersSteps(), 4096.bytes, onRequest = {
                    reached = true
                    respond(h3Head(Status.Ok))
                }).serve()
                assertTrue(!connection.closeErrorCode.isCompleted, "a reset stream is the stream's end, not the connection's")
            }
            assertTrue(!reached)
            assertEquals(Http3ErrorCode.GENERAL_PROTOCOL_ERROR, request.endedWith, "the stream is answered with the reset's own report")
        }
}

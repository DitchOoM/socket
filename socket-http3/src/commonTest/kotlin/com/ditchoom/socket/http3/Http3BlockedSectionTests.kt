package com.ditchoom.socket.http3

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.socket.TransportConfig
import com.ditchoom.socket.http3.codec.Http3ErrorCode
import com.ditchoom.socket.http3.codec.Http3Frame
import com.ditchoom.socket.http3.codec.Http3Request
import com.ditchoom.socket.http3.codec.Http3Setting
import com.ditchoom.socket.http3.codec.Http3SettingId
import com.ditchoom.socket.http3.codec.Http3StreamException
import com.ditchoom.socket.http3.codec.Http3StreamType
import com.ditchoom.socket.http3.codec.Http3Violation
import com.ditchoom.socket.http3.codec.InsertCount
import com.ditchoom.socket.http3.codec.QpackDecoderInstruction
import com.ditchoom.socket.http3.codec.QpackDecoderInstructionCodec
import com.ditchoom.socket.http3.codec.QpackEncoderInstruction
import com.ditchoom.socket.http3.codec.QpackEncoderInstructionCodec
import com.ditchoom.socket.http3.codec.QpackFieldSectionPrefix
import com.ditchoom.socket.http3.codec.QpackPrefixedInteger
import com.ditchoom.socket.quic.QuicIncomingStream
import com.ditchoom.socket.testkit.flight.recordedTest
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.flow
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
    private fun encoderBytes(instruction: QpackEncoderInstruction): List<Int> {
        val buf = BufferFactory.Default.allocate(256)
        QpackEncoderInstructionCodec.encode(buf, instruction)
        buf.resetForRead()
        return H3Wire.ints(buf)
    }

    /** HEADERS whose one field is dynamic entry 0, which the peer's encoder stream has yet to insert (Required Insert Count 1). */
    private fun blockedHeaders(): List<Int> {
        val section: PlatformBuffer = BufferFactory.Default.allocate(32)
        QpackFieldSectionPrefix.encode(section, InsertCount(1), 0, 4096 / 32)
        QpackPrefixedInteger.encode(section, 0, prefixBits = 4, firstByteFlags = 0x10) // post-base index 0
        section.resetForRead()
        return H3Wire.frame(Http3Frame.Headers(section))
    }

    private fun decoderInstructions(written: List<Int>): List<QpackDecoderInstruction> {
        val buf = BufferFactory.Default.allocate(written.size.coerceAtLeast(1))
        for (b in written.drop(1)) buf.writeByte(b.toByte())
        buf.resetForRead()
        return buildList { while (buf.remaining() > 0) add(QpackDecoderInstructionCodec.decode(buf)) }
    }

    private val get = Http3Request(method = "GET", authority = "h.test", path = "/")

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
        block: suspend (Http3Connection) -> T,
    ): T =
        coroutineScope {
            val sinks =
                ArrayDeque<com.ditchoom.socket.quic.QuicSendStream>(
                    listOf(FakeSend(2, ScriptedPeer(emptyList())), FakeSend(6, ScriptedPeer(emptyList())), FakeSend(10, decoderSink)),
                )
            val peers =
                flow {
                    for (s in incoming) emit(s)
                    delay(liveFor)
                }
            val scope = FakeQuicConnection(sinks, incoming = peers, bidi = ArrayDeque(listOf(FakeStream(0, response))))
            block(bootstrapClient(this, scope, TransportConfig()))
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
                    com.ditchoom.socket.http3.codec
                        .Http3StreamId(0),
                ) in
                    decoderInstructions(decoderSink.written),
                "the encoder is told the stream's section is abandoned (RFC 9204 §4.4.2)",
            )
        }

    @Test
    fun aResponseWaitingForTheEncoderStreamEndsWhenTheConnectionDoes() =
        recordedTest {
            // The response never finishes and the encoder never inserts; the connection ends after 2 s.
            val response = StalledStream(prefix = blockedHeaders())
            val failure =
                coroutineScope {
                    val sinks =
                        ArrayDeque<com.ditchoom.socket.quic.QuicSendStream>(
                            listOf(
                                FakeSend(2, ScriptedPeer(emptyList())),
                                FakeSend(6, ScriptedPeer(emptyList())),
                                FakeSend(10, ScriptedPeer(emptyList())),
                            ),
                        )
                    val peers = flow<QuicIncomingStream> { delay(2.seconds) }
                    val scope = FakeQuicConnection(sinks, incoming = peers, bidi = ArrayDeque(listOf(FakeStream(0, response))))
                    val c = bootstrapClient(this, scope, TransportConfig())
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
                    assertEquals(200, r.status)
                    val b = r.readFullBody()
                    b.readString(b.remaining(), com.ditchoom.buffer.Charset.UTF8).also { r.close() }
                }
            assertEquals("hello", body)
        }

    // --- the server role ---------------------------------------------------------------------------------------------

    @Test
    fun aRequestWaitingForTheEncoderStreamEndsWhenThePeerResetsIt_andNeverReachesTheHandler() =
        recordedTest {
            var reached = false
            val request = ScriptedPeer(listOf(blockedHeaders()), PeerEnd.Reset(0x10c))
            coroutineScope {
                val config = TransportConfig()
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
                Http3ServerConnection(this, QuicLink(connection, config), config, 4096, onRequest = { reached = true }).serve()
                assertTrue(!connection.closeErrorCode.isCompleted, "a reset stream is the stream's end, not the connection's")
            }
            assertTrue(!reached)
            assertEquals(Http3ErrorCode.GENERAL_PROTOCOL_ERROR, request.endedWith, "the stream is answered with the reset's own report")
        }
}

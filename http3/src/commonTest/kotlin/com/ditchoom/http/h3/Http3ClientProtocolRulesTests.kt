package com.ditchoom.http.h3

import com.ditchoom.buffer.bytes
import com.ditchoom.http.Status
import com.ditchoom.http.h3.server.Http3ServerConnection
import com.ditchoom.leakkit.leaked
import com.ditchoom.testkit.flight.recordedTest
import com.ditchoom.testshared.FixtureBuffers
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.withTimeout
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.time.Duration.Companion.seconds

/**
 * What h3spec found a server of ours accept from a client that RFC 9114 §5.2, §6.2.2, §7.2.3, §7.2.7 and RFC 9204 §4.3, §4.4
 * make a connection error, each a row that closes the connection with the code, and its legal neighbour that does not.
 */
class Http3ClientProtocolRulesTests {
    @AfterTest
    fun giveBackFixtureBuffers() = FixtureBuffers.releaseAll()

    private val settings = Http3Frame.Settings(listOf(Http3Setting(Http3SettingId.QPACK_MAX_TABLE_CAPACITY, 0L)))

    /** The close code of a static-QPACK server fed [streams] (and a control stream ending with [afterSettings]), or null when it held. */
    private suspend fun closeCodeAfter(
        afterSettings: List<Http3Frame> = emptyList(),
        vararg streams: com.ditchoom.quic.QuicIncomingStream,
    ): Long? {
        var code: Long? = null
        coroutineScope {
            val config = TransportConfig.Default.leaked()
            val control =
                peerStream(
                    2,
                    OpenCriticalStream(
                        listOf(Http3StreamType.CONTROL.toInt()) + H3Wire.frame(settings) + afterSettings.flatMap { H3Wire.frame(it) },
                    ),
                )
            val connection =
                FakeQuicConnection(uniSinks(*serverUniIds), incoming = flow { for (s in listOf(control) + streams) emit(s) })
            Http3ServerConnection(this, QuicLink(connection, config), config.inCallersSteps(), 0.bytes, onRequest = {
                respond(h3Head(Status(200)))
            }).serve()
            if (connection.closeErrorCode.isCompleted) code = withTimeout(5.seconds) { connection.closeErrorCode.await() }
        }
        return code
    }

    /** RFC 9114 §7.2.7: a MAX_PUSH_ID is accepted and its value ignored (this server never pushes), but it may not go down. */
    @Test
    fun aMaxPushIdThatGoesDownIsAnIdError_oneThatHoldsIsNot() =
        recordedTest {
            assertEquals(Http3ErrorCode.ID_ERROR, closeCodeAfter(listOf(Http3Frame.MaxPushId(5), Http3Frame.MaxPushId(3))))
            assertEquals(null, closeCodeAfter(listOf(Http3Frame.MaxPushId(5), Http3Frame.MaxPushId(5), Http3Frame.MaxPushId(6))))
        }

    @Test
    fun aGoawayThatGoesUpIsAnIdError_oneThatHoldsIsNot() =
        recordedTest {
            assertEquals(Http3ErrorCode.ID_ERROR, closeCodeAfter(listOf(Http3Frame.GoAway(0), Http3Frame.GoAway(4))))
            assertEquals(null, closeCodeAfter(listOf(Http3Frame.GoAway(4), Http3Frame.GoAway(4), Http3Frame.GoAway(0))))
        }

    /** RFC 9114 §7.2.3: CANCEL_PUSH names a push the server promised; this one promises none. */
    @Test
    fun aCancelPushForAPushNeverPromisedIsAnIdError() =
        recordedTest {
            assertEquals(Http3ErrorCode.ID_ERROR, closeCodeAfter(listOf(Http3Frame.CancelPush(0))))
            assertEquals(Http3ErrorCode.ID_ERROR, closeCodeAfter(listOf(Http3Frame.MaxPushId(5), Http3Frame.CancelPush(0))))
        }

    @Test
    fun aClientPushStreamIsAStreamCreationError() =
        recordedTest {
            val push = peerStream(6, OpenCriticalStream(listOf(Http3StreamType.PUSH.toInt(), 0x00)))
            assertEquals(Http3ErrorCode.STREAM_CREATION_ERROR, closeCodeAfter(emptyList(), push))
        }

    @Test
    fun aCancelPushOnARequestStreamIsFrameUnexpected_howeverItsPayloadReads() =
        recordedTest {
            for (frame in listOf(listOf(0x03, 0x00), H3Wire.frame(Http3Frame.CancelPush(0)))) {
                val request = peerStream(0, ScriptedPeer(listOf(frame + H3Wire.headers(":method" to "GET"))))
                assertEquals(Http3ErrorCode.FRAME_UNEXPECTED, closeCodeAfter(emptyList(), request), "frame $frame")
            }
        }

    @Test
    fun aStaticServerReadsTheQpackStreamsItKeepsNoTableFor() =
        recordedTest {
            // SetDynamicTableCapacity 10000000000 on the encoder stream; InsertCountIncrement 0 and 1 on the decoder stream.
            val encoder =
                peerStream(6, OpenCriticalStream(listOf(Http3StreamType.QPACK_ENCODER.toInt(), 0x3f, 0xe1, 0xc7, 0xaf, 0xa0, 0x25)))
            assertEquals(Http3ErrorCode.QPACK_ENCODER_STREAM_ERROR, closeCodeAfter(emptyList(), encoder))
            for (increment in listOf(0x00, 0x01)) {
                val decoder = peerStream(10, OpenCriticalStream(listOf(Http3StreamType.QPACK_DECODER.toInt(), increment)))
                assertEquals(Http3ErrorCode.QPACK_DECODER_STREAM_ERROR, closeCodeAfter(emptyList(), decoder), "increment $increment")
            }
            // SetDynamicTableCapacity 0, and a stream cancellation, are legal against no table.
            val quietEncoder = peerStream(6, OpenCriticalStream(listOf(Http3StreamType.QPACK_ENCODER.toInt(), 0x20)))
            val cancel = peerStream(10, OpenCriticalStream(listOf(Http3StreamType.QPACK_DECODER.toInt(), 0x44)))
            assertFalse(closeCodeAfter(emptyList(), quietEncoder, cancel) != null, "legal instructions leave the connection open")
        }

    @Test
    fun aQpackStreamEndingInsideAnInstructionIsAClosedCriticalStream() =
        recordedTest {
            // 0x3f is the first octet of a Set Dynamic Table Capacity that goes on; the stream then ends.
            for ((id, type) in listOf(6L to Http3StreamType.QPACK_ENCODER, 10L to Http3StreamType.QPACK_DECODER)) {
                val ends = peerStream(id, ScriptedPeer(listOf(listOf(type.toInt(), 0x3f))))
                assertEquals(Http3ErrorCode.CLOSED_CRITICAL_STREAM, closeCodeAfter(emptyList(), ends), "stream type $type")
            }
        }
}

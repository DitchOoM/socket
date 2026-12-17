package com.ditchoom.http.h3

import com.ditchoom.leakkit.leaked
import com.ditchoom.testkit.flight.recordedTest
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.time.Duration.Companion.seconds

/**
 * What a client must refuse from a server under RFC 9114 §5.2, §7.2.3 and RFC 9204 §4.4: each a row that closes the
 * connection with the code, and its legal neighbour that does not.
 */
class Http3ServerProtocolRulesTests {
    private val settings = Http3Frame.Settings(listOf(Http3Setting(Http3SettingId.QPACK_MAX_TABLE_CAPACITY, 0L)))

    /** The close code of a client (with [maxPushId]) fed a control stream of SETTINGS and [afterSettings], and [streams], or null when it held. */
    private suspend fun closeCodeAfter(
        afterSettings: List<Http3Frame> = emptyList(),
        maxPushId: Long = -1,
        vararg streams: com.ditchoom.quic.QuicIncomingStream,
    ): Long? {
        val closed = CompletableDeferred<Long>()
        coroutineScope {
            val control =
                peerStream(
                    3,
                    OpenCriticalStream(
                        listOf(Http3StreamType.CONTROL.toInt()) + H3Wire.frame(settings) + afterSettings.flatMap { H3Wire.frame(it) },
                    ),
                )
            val connection =
                FakeQuicConnection(uniSinks(*clientUniIds), incoming = flow { for (s in listOf(control) + streams) emit(s) })
            bootstrapClient(this, connection, TransportConfig.Default.leaked(), maxPushId)
            launch { withTimeoutOrNull(5.seconds) { closed.complete(connection.closeErrorCode.await()) } }
        }
        return if (closed.isCompleted) closed.await() else null
    }

    @Test
    fun aGoawayThatGoesUpIsAnIdError_oneThatHoldsIsNot() =
        recordedTest {
            assertEquals(Http3ErrorCode.ID_ERROR, closeCodeAfter(listOf(Http3Frame.GoAway(0), Http3Frame.GoAway(4))))
            assertNull(closeCodeAfter(listOf(Http3Frame.GoAway(4), Http3Frame.GoAway(4), Http3Frame.GoAway(0))))
        }

    /** RFC 9114 §7.2.3: a push id above the maximum this client allowed is an error; one not yet promised may be reordering. */
    @Test
    fun aCancelPushAboveTheAllowedPushIdIsAnIdError_oneNotYetPromisedIsNot() =
        recordedTest {
            assertEquals(
                Http3ErrorCode.ID_ERROR,
                closeCodeAfter(listOf(Http3Frame.CancelPush(0))),
                "push disabled: every id is above the maximum",
            )
            assertEquals(Http3ErrorCode.ID_ERROR, closeCodeAfter(listOf(Http3Frame.CancelPush(6)), maxPushId = 5))
            assertNull(closeCodeAfter(listOf(Http3Frame.CancelPush(0), Http3Frame.CancelPush(5)), maxPushId = 5))
        }

    @Test
    fun aDecoderStreamInstructionAgainstNoEncoderIsADecoderStreamError_aCancellationIsNot() =
        recordedTest {
            for (increment in listOf(0x00, 0x01)) {
                val decoder = peerStream(11, OpenCriticalStream(listOf(Http3StreamType.QPACK_DECODER.toInt(), increment)))
                assertEquals(
                    Http3ErrorCode.QPACK_DECODER_STREAM_ERROR,
                    closeCodeAfter(emptyList(), -1, decoder),
                    "increment $increment",
                )
            }
            val cancel = peerStream(11, OpenCriticalStream(listOf(Http3StreamType.QPACK_DECODER.toInt(), 0x44)))
            assertNull(closeCodeAfter(emptyList(), -1, cancel))
        }
}

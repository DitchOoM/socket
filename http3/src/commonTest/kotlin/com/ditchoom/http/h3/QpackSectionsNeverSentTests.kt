package com.ditchoom.http.h3

import com.ditchoom.buffer.bytes
import com.ditchoom.http.Authority
import com.ditchoom.http.Method
import com.ditchoom.http.RequestTarget
import com.ditchoom.http.Responded
import com.ditchoom.http.Status
import com.ditchoom.http.h3.client.Http3Request
import com.ditchoom.http.h3.server.Http3ServerConnection
import com.ditchoom.http.h3.server.Http3ServerExchange
import com.ditchoom.http.h3.server.Http3ServerOptions
import com.ditchoom.io.Deadline
import com.ditchoom.leakkit.leaked
import com.ditchoom.quic.Gone
import com.ditchoom.quic.QuicAppErrorCode
import com.ditchoom.quic.QuicIncomingStream
import com.ditchoom.quic.QuicSendStream
import com.ditchoom.sansio.AllLayers
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.testkit.flight.recordedTest
import com.ditchoom.testshared.FixtureBuffers
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.TestScope
import kotlin.coroutines.ContinuationInterceptor
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.time.Duration.Companion.seconds

/**
 * RFC 9204 §2.1.1: an entry a section references is not evicted until the peer let the section go. The peer never hears of a
 * section whose write QUIC refused, so nothing but this side can: two such sections with a value of half the table each, and the
 * third message's own value must still find room.
 */
class QpackSectionsNeverSentTests {
    @AfterTest
    fun giveBackFixtureBuffers() = FixtureBuffers.releaseAll()

    private val stoppedByPeer = Gone.PeerStopped(QuicAppErrorCode(Http3ErrorCode.REQUEST_CANCELLED))
    private val encoderSink = ScriptedPeer(emptyList())
    private val decoderSink = ScriptedPeer(emptyList())

    /** The header names this side put in its table, in the order it told the peer's decoder. */
    private fun inserted(): List<String> {
        val written = encoderSink.written.drop(1)
        val bytes = FixtureBuffers.allocate(written.size.coerceAtLeast(1).bytes)
        for (b in written) bytes.writeByte(b.toByte())
        bytes.resetForRead()
        return buildList {
            while (bytes.remaining() > 0) {
                val instruction = QpackEncoderInstructionCodec.decode(bytes, null)
                if (instruction is QpackEncoderInstruction.InsertWithLiteralName) add(instruction.name)
            }
        }
    }

    private fun halfATable(n: Int) = fieldsOf("x-$n" to "v".repeat(HALF))

    /** The peer's SETTINGS and its QPACK streams: its decoder acknowledges [inserts] insertions at five seconds, and no section. */
    private fun peerStreams(
        ids: LongArray,
        inserts: Int,
    ): List<QuicIncomingStream> {
        val (control, encoder, decoder) = ids.toList()
        return listOf(
            H3Wire.control(
                control,
                Http3Setting(Http3SettingId.QPACK_MAX_TABLE_CAPACITY, TABLE.toLong()),
                Http3Setting(Http3SettingId.QPACK_BLOCKED_STREAMS, 100L),
            ),
            peerStream(encoder, OpenCriticalStream(listOf(Http3StreamType.QPACK_ENCODER.toInt()))),
            peerStream(
                decoder,
                SilentThenSpeakingStream(
                    first = listOf(Http3StreamType.QPACK_DECODER.toInt()),
                    silence = 5.seconds,
                    // Insert Count Increment: 00, then the count in six bits.
                    afterSilence = listOf(inserts),
                    stayOpenFor = 30.seconds,
                    endsWith = StreamEnding.ConnectionGone(),
                ),
            ),
        )
    }

    private suspend fun TestScope.serves(
        waits: Http3ServerOptions = Http3ServerOptions.Default,
        requests: Flow<QuicIncomingStream>,
        onRequest: suspend Http3ServerExchange.() -> Responded,
    ) = coroutineScope {
        val config = TransportConfig.Default.leaked().withWorkers(currentCoroutineContext()[ContinuationInterceptor] as CoroutineDispatcher)
        val sinks: ArrayDeque<QuicSendStream> = uniSinks(3L)
        sinks.addLast(FakeSend(7L, encoderSink))
        sinks.addLast(FakeSend(11L, decoderSink))
        val connection =
            FakeQuicConnection(
                sinks,
                incoming =
                    flow {
                        for (stream in peerStreams(clientUniIds, inserts = 2)) emit(stream)
                        delay(1.seconds)
                        requests.collect { emit(it) }
                    },
            )
        Http3ServerConnection(this, QuicLink(connection, config), config, TABLE.bytes, onRequest = onRequest, waits = waits).serve()
    }

    private fun request(id: Long): FakeStream =
        FakeStream(
            id,
            ScriptedPeer(
                listOf(H3Wire.headers(":method" to "GET", ":scheme" to "https", ":authority" to "h.test", ":path" to "/")),
            ),
        )

    @Test
    fun responsesTheClientNoLongerWantsPinNothing() =
        recordedTest {
            var answered = 0
            serves(
                requests =
                    flow {
                        emit(request(0).apply { send.refuseWith = stoppedByPeer })
                        emit(request(4).apply { send.refuseWith = stoppedByPeer })
                        delay(5.seconds)
                        emit(request(8))
                    },
            ) { respond(h3Head(Status.Ok, halfATable(answered++))) }
            assertEquals(listOf("x-0", "x-1", "x-2"), inserted())
        }

    @Test
    fun requestsWhoseHeadWasRefusedPinNothing() =
        recordedTest {
            coroutineScope {
                val sinks: ArrayDeque<QuicSendStream> = uniSinks(2L)
                sinks.addLast(FakeSend(6L, encoderSink))
                sinks.addLast(FakeSend(10L, decoderSink))
                val refused = List(2) { FakeStream(4L * it, ScriptedPeer(emptyList())).apply { send.refuseWith = stoppedByPeer } }
                val answered = FakeStream(8L, ScriptedPeer(listOf(H3Wire.headers(":status" to "200"))))
                val connection =
                    FakeQuicConnection(
                        sinks,
                        incoming =
                            flow {
                                for (stream in peerStreams(serverUniIds, inserts = 3)) emit(stream)
                                delay(20.seconds)
                            },
                        bidi = ArrayDeque(refused + answered),
                    )
                val client = bootstrapClient(this, connection)
                delay(1.seconds)
                repeat(2) { assertFailsWith<Http3TransportException> { client.request(asking(it)) } }
                delay(5.seconds)
                client.request(asking(2)).close()
            }
            // The authority went in too, by its static name; the third request refreshes it before its own field finds room.
            assertEquals(listOf("x-0", "x-1", "x-2"), inserted())
        }

    /** The peer's decoder says nothing of any section: the observer hears of it once, when this side stops referencing its table. */
    @OptIn(ExperimentalSansIoApi::class)
    @Test
    fun aPeerThatAnswersNoSectionIsToldOnce() =
        recordedTest {
            // Its level alone: what every request says at Info overflows the observer's lane before a runtime with one thread drains it.
            val told = ToldFacts(least = AllLayers.Warning)
            val requests = QpackEncoder.MAX_OUTSTANDING_SECTIONS + 3
            coroutineScope {
                val sinks: ArrayDeque<QuicSendStream> = uniSinks(2L)
                sinks.addLast(FakeSend(6L, encoderSink))
                sinks.addLast(FakeSend(10L, decoderSink))
                val streams = List(requests) { FakeStream(4L * it, ScriptedPeer(listOf(H3Wire.headers(":status" to "200")))) }
                val connection =
                    FakeQuicConnection(
                        sinks,
                        incoming =
                            flow {
                                for (stream in peerStreams(serverUniIds, inserts = 2)) emit(stream)
                                delay(20.seconds)
                            },
                        bidi = ArrayDeque(streams),
                    )
                val client = bootstrapClient(this, connection, told.config)
                delay(1.seconds)
                client.request(asking(0)).close()
                // Its insertions are acknowledged, so the ones after it are not held to the peer's blocked streams.
                delay(5.seconds)
                repeat(requests - 1) { client.request(asking(0)).close() }
            }
            val fact = told.next<FieldSectionsUnanswered>()
            assertEquals(H3Role.Client to QpackEncoder.MAX_OUTSTANDING_SECTIONS, fact.role to fact.sections)
            assertEquals(1, told.allTold().count { it is FieldSectionsUnanswered })
        }

    private fun asking(n: Int) =
        Http3Request(method = Method.Get, authority = Authority("h.test"), path = RequestTarget("/"), headers = halfATable(n))

    /** The handler answered without the content, whose rest did not come in time: a trailing section on its way is never read. */
    @Test
    fun aRequestWhoseContentNeverEndedIsCancelledAtTheEncoder() =
        recordedTest {
            val head = H3Wire.headers(":method" to "POST", ":scheme" to "https", ":authority" to "h.test", ":path" to "/")
            serves(
                waits = Http3ServerOptions.Default.withContentWait(Deadline.Within(3.seconds)),
                requests = flow { emit(peerStream(0, StalledStream(prefix = head + H3Wire.data("part")))) },
            ) { respond(h3Head(Status.Ok)) }
            // The stream's type, then Stream Cancellation of stream 0 (01, a 6-bit id).
            assertEquals(listOf(Http3StreamType.QPACK_DECODER.toInt(), 0x40), decoderSink.written)
        }

    private companion object {
        const val TABLE = 4096

        /** Two entries of this value fill [TABLE] (RFC 9204 §3.2.1: name, value and 32 bytes each), and nothing fits beside them. */
        const val HALF = 1970
    }
}

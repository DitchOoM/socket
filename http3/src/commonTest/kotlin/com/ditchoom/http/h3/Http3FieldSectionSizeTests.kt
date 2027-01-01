package com.ditchoom.http.h3

import com.ditchoom.buffer.Default
import com.ditchoom.buffer.MiB
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.codec.DecodeContext
import com.ditchoom.http.Authority
import com.ditchoom.http.HeadLimits
import com.ditchoom.http.Method
import com.ditchoom.http.RequestTarget
import com.ditchoom.http.Responded
import com.ditchoom.http.Status
import com.ditchoom.http.h3.client.Http3Connection
import com.ditchoom.http.h3.client.Http3Request
import com.ditchoom.http.h3.server.Http3ServerConnection
import com.ditchoom.http.h3.server.Http3ServerExchange
import com.ditchoom.http.h3.server.Http3Told
import com.ditchoom.io.read
import com.ditchoom.io.retainAll
import com.ditchoom.leakkit.leaked
import com.ditchoom.outcome.orReturn
import com.ditchoom.quic.QuicIncomingStream
import com.ditchoom.quic.QuicSendStream
import com.ditchoom.testkit.flight.recordedTest
import com.ditchoom.testshared.FixtureBuffers
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.flow
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** RFC 9114 §4.2.2: SETTINGS_MAX_FIELD_SECTION_SIZE is advertised, enforced on receive, and respected on send, in both roles. */
class Http3FieldSectionSizeTests {
    @AfterTest
    fun giveBackFixtureBuffers() = FixtureBuffers.releaseAll()

    private val limit = 64L * 1024

    private val requestHead =
        listOf(
            QpackHeaderField(":method", "GET"),
            QpackHeaderField(":scheme", "https"),
            QpackHeaderField(":authority", "h.test"),
            QpackHeaderField(":path", "/"),
        )

    /** [head] plus one field whose value is padded so the whole section is exactly [size] bytes by §4.2.2's count. */
    private fun sizedTo(
        size: Long,
        head: List<QpackHeaderField>,
    ): List<QpackHeaderField> {
        val fixed = head.sumOf { qpackEntrySize(it.name, it.value) } + qpackEntrySize("x-pad", "")
        return head + QpackHeaderField("x-pad", "p".repeat((size - fixed).toInt()))
    }

    private fun settingsIn(written: List<Int>): Http3Frame.Settings {
        // The stream-type prefix (one byte), then the SETTINGS frame.
        val buf = FixtureBuffers.allocate(written.size.bytes)
        for (b in written.drop(1)) buf.writeByte(b.toByte())
        buf.resetForRead()
        return assertIs<Http3Frame.Settings>(HandwrittenHttp3FrameCodec.decode(buf, DecodeContext.Empty))
    }

    // --- advertised ---------------------------------------------------------------------------------------------------

    @Test
    fun theClientAdvertisesTheLimit() =
        recordedTest {
            val control = ScriptedPeer(emptyList())
            coroutineScope {
                val sinks =
                    ArrayDeque<QuicSendStream>(
                        listOf(FakeSend(2, control), FakeSend(6, ScriptedPeer(emptyList())), FakeSend(10, ScriptedPeer(emptyList()))),
                    )
                bootstrapClient(this, FakeQuicConnection(sinks), TransportConfig.Default.leaked())
            }
            assertEquals(limit, settingsIn(control.written).entries.single { it.identifier == Http3SettingId.MAX_FIELD_SECTION_SIZE }.value)
        }

    @Test
    fun theServerAdvertisesTheLimit() =
        recordedTest {
            val control = ScriptedPeer(emptyList())
            coroutineScope {
                val sinks =
                    ArrayDeque<QuicSendStream>(
                        listOf(FakeSend(3, control), FakeSend(7, ScriptedPeer(emptyList())), FakeSend(11, ScriptedPeer(emptyList()))),
                    )
                val config = TransportConfig.Default.leaked()
                Http3ServerConnection(
                    this,
                    QuicLink(
                        FakeQuicConnection(
                            sinks,
                            incoming =
                                flow<QuicIncomingStream> {
                                },
                        ),
                        config,
                    ),
                    config.inCallersSteps(),
                    0.bytes,
                    onRequest = { respond(h3Head(Status.NotFound)) },
                ).serve()
            }
            assertEquals(limit, settingsIn(control.written).entries.single { it.identifier == Http3SettingId.MAX_FIELD_SECTION_SIZE }.value)
        }

    // --- received: the server's request head ------------------------------------------------------------------------

    private suspend fun serveRequest(
        pieces: List<List<Int>>,
        onRequest: suspend Http3ServerExchange.() -> Responded,
        vararg clientSettings: Http3Setting,
        head: HeadLimits = HeadLimits.Default,
    ): ScriptedPeer {
        val peer = ScriptedPeer(pieces)
        coroutineScope {
            val config = TransportConfig.Default.leaked()
            val connection =
                FakeQuicConnection(
                    uniSinks(*serverUniIds),
                    incoming = flow { for (s in listOf(H3Wire.control(2, *clientSettings), peerStream(0, peer))) emit(s) },
                )
            Http3ServerConnection(
                this,
                QuicLink(connection, config),
                config.inCallersSteps(),
                0.bytes,
                onRequest = onRequest,
                options = Http3Told(head = head),
            ).serve()
        }
        return peer
    }

    @Test
    fun aRequestHeadAtTheLimitIsServed_oneByteOverIsAStreamError() =
        recordedTest {
            val reached = mutableListOf<Boolean>()
            for ((size, served) in listOf(limit to true, limit + 1 to false)) {
                var ran = false
                val peer =
                    serveRequest(listOf(H3Wire.headers(sizedTo(size, requestHead))), {
                        ran = true
                        respond(h3Head(Status(200)))
                    })
                assertEquals(served, ran, "a request head of $size bytes against the limit $limit")
                if (!served) {
                    assertEquals(
                        Http3ErrorCode.MESSAGE_ERROR,
                        peer.endedWith,
                        "a head over the limit resets its stream with H3_MESSAGE_ERROR",
                    )
                }
                reached += ran
            }
            assertEquals(listOf(true, false), reached)
        }

    /** Whether a request whose head is [fields] is served by a server whose heads are bounded by [head], and what its stream ended with. */
    private suspend fun served(
        fields: List<QpackHeaderField>,
        head: HeadLimits,
        frame: (List<QpackHeaderField>) -> List<Int> = { H3Wire.headers(it) },
    ): Pair<Boolean, ScriptedPeer> {
        var ran = false
        val peer =
            serveRequest(listOf(frame(fields)), {
                ran = true
                respond(h3Head(Status(200)))
            }, head = head)
        return ran to peer
    }

    @Test
    fun aHeadIsHeldToTheServersOwnSize() =
        recordedTest {
            val own = HeadLimits.Default.withMaxHeadBytes(1000.bytes)
            assertTrue(served(sizedTo(1000, requestHead), own).first, "a head of the size the server takes")
            val (ran, peer) = served(sizedTo(1001, requestHead), own)
            assertFalse(ran, "a head of one byte more")
            assertEquals(Http3ErrorCode.MESSAGE_ERROR, peer.endedWith)
        }

    @Test
    fun aHeadIsHeldToTheServersNumberOfFields() =
        recordedTest {
            val own = HeadLimits.Default.withMaxFields(3)
            val fields = { count: Int -> requestHead + List(count) { QpackHeaderField("x-$it", "1") } }
            assertTrue(served(fields(3), own).first, "as many fields as the server takes, pseudo-header fields not counted")
            val (ran, peer) = served(fields(4), own)
            assertFalse(ran, "one field more")
            assertEquals(Http3ErrorCode.MESSAGE_ERROR, peer.endedWith)
        }

    /** The frame's head alone came: what it says is enough. */
    @Test
    fun aHeadIsRefusedForTheLengthItsFrameSays() =
        recordedTest {
            val own = HeadLimits.Default.withMaxHeadBytes(1000.bytes)
            // HEADERS, and a length of 1001 as a varint of two bytes (RFC 9000 section 16).
            val (ran, peer) = served(requestHead, own) { listOf(0x01, 0x43, 0xE9) }
            assertFalse(ran)
            assertEquals(Http3ErrorCode.MESSAGE_ERROR, peer.endedWith)
        }

    // --- received: the client's response head and trailers ---------------------------------------------------------

    private suspend fun <T> client(
        pieces: List<List<Int>>,
        block: suspend (Http3Connection, ScriptedPeer) -> T,
        vararg serverSettings: Http3Setting,
    ): T {
        val peer = ScriptedPeer(pieces)
        return coroutineScope {
            val incoming = if (serverSettings.isEmpty()) emptyList() else listOf(H3Wire.control(3, *serverSettings))
            val scope = FakeQuicConnection(uniSinks(*clientUniIds), incoming = incoming, bidi = ArrayDeque(listOf(FakeStream(0, peer))))
            val connection = bootstrapClient(this, scope, TransportConfig.Default.leaked())
            block(connection, peer)
        }
    }

    private val get = Http3Request(method = Method.Get, authority = Authority("h.test"), path = RequestTarget("/"))

    @Test
    fun aResponseHeadAtTheLimitIsRead_oneByteOverIsAStreamError() =
        recordedTest {
            val status = listOf(QpackHeaderField(":status", "200"))
            client(listOf(H3Wire.headers(sizedTo(limit, status))), { c, _ -> c.request(get).close() })
            val error =
                client(listOf(H3Wire.headers(sizedTo(limit + 1, status))), { c, peer ->
                    val e = assertFailsWith<Http3StreamException> { c.request(get) }
                    assertEquals(Http3ErrorCode.MESSAGE_ERROR, peer.endedWith)
                    assertNull(c.connectionErrorOrNull, "the section is refused, the connection is not")
                    e
                })
            assertEquals(Http3Violation.Fields.FieldSectionTooLarge(limit.bytes), error.violation)
        }

    @Test
    fun aTrailerSectionOverTheLimitFailsTheBody_inBothReads() =
        recordedTest {
            val status = listOf(QpackHeaderField(":status", "200"))
            val bytes = H3Wire.headers(status) + H3Wire.data("hi") + H3Wire.headers(sizedTo(limit + 1, emptyList()))
            client(listOf(bytes), { c, _ ->
                val response = c.request(get)
                assertEquals(2, response.body.read { remaining }.fold({ it }, { error("$it") }))
                val first = assertFailsWith<Http3StreamException> { response.body.read { remaining } }
                assertEquals(Http3Violation.Fields.FieldSectionTooLarge(limit.bytes), first.violation)
                assertFailsWith<Http3StreamException> {
                    response.body
                        .retainAll(64.MiB)
                        .orReturn { throw AssertionError("body: $it") }
                        .use { it.contiguous() }
                }
                response.close()
            })
        }

    // --- sent: the peer's advertised limit ---------------------------------------------------------------------------

    @Test
    fun aRequestTheServerWouldRefuseIsNotSent() =
        recordedTest {
            val small = Http3Setting(Http3SettingId.MAX_FIELD_SECTION_SIZE, 200L)
            val okResponse = H3Wire.headers(":status" to "200")
            client(listOf(okResponse), { c, peer ->
                c.peerSettings()
                val tooBig = get.withHeaders(fieldsOf("x-big" to "b".repeat(300)))
                val e = assertFailsWith<Http3StreamException> { c.request(tooBig) }
                assertIs<Http3Violation.Fields.FieldSectionExceedsPeerLimit>(e.violation)
                assertTrue(peer.written.isEmpty(), "nothing of it reached the stream")
                // A request that fits is sent on the same connection.
                c.request(get).close()
                assertTrue(peer.written.isNotEmpty())
            }, small)
        }

    @Test
    fun aResponseTheClientWouldRefuseIsNotSent() =
        recordedTest {
            val failure = CompletableDeferred<Http3StreamException>()
            val peer =
                serveRequest(
                    listOf(H3Wire.headers(requestHead)),
                    {
                        try {
                            respond(h3Head(Status(200), fieldsOf("x-big" to "b".repeat(300))))
                        } catch (e: Http3StreamException) {
                            failure.complete(e)
                            respond(h3Head(Status(204)))
                        }
                    },
                    Http3Setting(Http3SettingId.MAX_FIELD_SECTION_SIZE, 200L),
                )
            assertTrue(failure.isCompleted, "the oversized response was refused before it was sent")
            val e = failure.await()
            assertIs<Http3Violation.Fields.FieldSectionExceedsPeerLimit>(e.violation)
            assertTrue(peer.written.isNotEmpty(), "the smaller response that followed was sent")
        }
}

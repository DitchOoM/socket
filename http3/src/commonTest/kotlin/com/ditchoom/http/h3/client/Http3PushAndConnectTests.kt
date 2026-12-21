package com.ditchoom.http.h3.client

import com.ditchoom.http.Status
import com.ditchoom.buffer.bytes
import com.ditchoom.http.Authority
import com.ditchoom.http.Method
import com.ditchoom.http.RequestTarget
import com.ditchoom.http.h3.FakeQuicConnection
import com.ditchoom.http.h3.FakeStream
import com.ditchoom.http.h3.H3Wire
import com.ditchoom.http.h3.Http3ErrorCode
import com.ditchoom.http.h3.Http3Fault
import com.ditchoom.http.h3.Http3Frame
import com.ditchoom.http.h3.Http3Setting
import com.ditchoom.http.h3.Http3SettingId
import com.ditchoom.http.h3.Http3StreamException
import com.ditchoom.http.h3.Http3Violation
import com.ditchoom.http.h3.QpackHeaderField
import com.ditchoom.http.h3.QuicLink
import com.ditchoom.http.h3.ScriptedPeer
import com.ditchoom.http.h3.bootstrapClient
import com.ditchoom.http.h3.clientUniIds
import com.ditchoom.http.h3.peerStream
import com.ditchoom.http.h3.server.Http3ServerConnection
import com.ditchoom.http.h3.serverUniIds
import com.ditchoom.http.h3.uniSinks
import com.ditchoom.io.readEach
import com.ditchoom.leakkit.leaked
import com.ditchoom.testkit.flight.recordedTest
import com.ditchoom.testshared.FixtureBuffers
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlin.reflect.KClass
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * RFC 9114 §4.6 and §4.4 under the message rules of §4.1.2, §4.2, §4.3: a pushed response is held to what it
 * answers (the promised method's, however the promise and the push stream arrive), and a CONNECT is no message
 * this server serves, malformed or not.
 */
class Http3PushAndConnectTests {
    /** wasm's linear memory is not garbage collected: the buffers the fixtures took go back when each test is over. */
    @AfterTest
    fun giveBackFixtureBuffers() = FixtureBuffers.releaseAll()

    private fun response(vararg fields: Pair<String, String>) = H3Wire.headers(*fields)

    private class Row(
        val rule: String,
        val bytes: List<Int>,
        val violation: KClass<out Http3Violation>?,
        val method: String = "GET",
        val content: Int = 0,
    )

    private val rows =
        listOf(
            Row(
                "a pushed GET response is fine",
                response(":status" to "200", "content-length" to "2") + H3Wire.data("hi"),
                null,
                content = 2,
            ),
            // The wrong result before the push stream waited for its promise: read as a GET's, a HEAD's content-length failed it.
            Row(
                "a pushed HEAD response: content-length without content is legal",
                response(":status" to "200", "content-length" to "5"),
                null,
                "HEAD",
            ),
            Row("a pushed 204 with content-length is legal", response(":status" to "204", "content-length" to "5"), null),
            Row(
                "a pushed 103 is interim, the final response follows",
                response(":status" to "103") + response(":status" to "200", "content-length" to "2") + H3Wire.data("hi"),
                null,
                content = 2,
            ),
            Row(
                "a pushed GET response short of its content-length",
                response(":status" to "200", "content-length" to "5") + H3Wire.data("he"),
                Http3Fault.ContentLengthMismatch::class,
            ),
            Row(
                "a pushed response longer than its content-length",
                response(":status" to "200", "content-length" to "1") + H3Wire.data("he"),
                Http3Fault.ContentLengthMismatch::class,
            ),
            Row(
                "a pushed response with an upper-case name",
                response(":status" to "200", "X-A" to "1"),
                Http3Fault.FieldNameNotLowercase::class,
            ),
            Row(
                "a pushed response with a CRLF in a value",
                response(":status" to "200", "x-a" to "1\r\nx-b: 2"),
                Http3Fault.InvalidFieldValue::class,
            ),
            Row(
                "a pushed response with a connection-specific field",
                response(":status" to "200", "connection" to "close"),
                Http3Fault.ConnectionSpecificField::class,
            ),
            Row(
                "a pushed response with a pseudo-header in its trailers",
                response(":status" to "200") + H3Wire.data("hi") + response(":status" to "200"),
                Http3Fault.UnexpectedPseudoHeader::class,
            ),
        )

    private val get = Http3Request(method = Method.Get, authority = Authority("h.test"), path = RequestTarget("/"))

    private fun promiseFor(
        method: String,
        vararg extra: Pair<String, String>,
    ): List<Int> =
        H3Wire.frame(
            Http3Frame.PushPromise(
                0,
                H3Wire.section(
                    listOf(
                        QpackHeaderField(":method", method),
                        QpackHeaderField(":scheme", "https"),
                        QpackHeaderField(":authority", "h.test"),
                        QpackHeaderField(":path", "/pushed"),
                    ) + extra.map { QpackHeaderField(it.first, it.second) },
                ),
            ),
        )

    private fun splits(bytes: List<Int>): List<List<List<Int>>> =
        listOf(listOf(bytes)) + (1 until bytes.size).map { listOf(bytes.subList(0, it), bytes.subList(it, bytes.size)) }

    private suspend fun readAll(response: Http3Response): Int {
        var total = 0
        response.body.readEach {
            total += remaining
            skip()
        }
        return total
    }

    @Test
    fun aPushedResponseIsHeldToTheMethodItAnswers_whenItsStreamArrives() =
        recordedTest {
            for (row in rows) {
                for (pieces in splits(row.bytes)) {
                    val push = ScriptedPeer(listOf(listOf(0x01, 0x00)) + pieces)
                    val request = ScriptedPeer(listOf(promiseFor(row.method) + response(":status" to "200")))
                    var got: Result<Int>? = null
                    coroutineScope {
                        val scope =
                            FakeQuicConnection(
                                uniSinks(*clientUniIds),
                                incoming =
                                    flow {
                                        for (s in listOf(
                                            H3Wire.control(3, Http3Setting(Http3SettingId.QPACK_MAX_TABLE_CAPACITY, 0L)),
                                            peerStream(11, push),
                                        )) {
                                            emit(s)
                                        }
                                    },
                                bidi = ArrayDeque(listOf(FakeStream(0, request))),
                            )
                        val connection = bootstrapClient(this, scope, TransportConfig.Default.leaked(), maxPushId = 8)
                        connection.request(get).close()
                        val promised = connection.pushes.first()
                        assertEquals(row.method, promised.promisedRequest.method.token, row.rule)
                        got =
                            try {
                                val pushed = promised.response()
                                try {
                                    Result.success(readAll(pushed))
                                } finally {
                                    pushed.close()
                                }
                            } catch (e: Http3StreamException) {
                                Result.failure(e)
                            }
                        assertNull(connection.connectionError, "${row.rule}: a malformed pushed response is the push's error")
                    }
                    val where = "${row.rule} / split at ${pieces.first().size}"
                    val result = got ?: fail("$where: no result")
                    val expected = row.violation
                    if (expected == null) {
                        assertEquals(row.content, result.getOrElse { fail("$where: failed with $it") }, where)
                    } else {
                        val e =
                            result.exceptionOrNull()
                                ?: fail("$where: complete with ${result.getOrNull()} bytes; expected ${expected.simpleName}")
                        assertEquals(expected, (e as Http3StreamException).violation::class, "$where: ${e.violation}")
                        if (!push.finDelivered) {
                            assertEquals(
                                Http3ErrorCode.MESSAGE_ERROR,
                                push.endedWith,
                                "$where: the push stream is reset",
                            )
                        }
                    }
                }
            }
        }

    private class Broken(
        val rule: String,
        val bytes: List<Int>,
        val code: Long,
    )

    // RFC 9114 §4.1, §7.1, §7.2: what a frame on a message stream gets wrong is the connection's error.
    private val brokenFrames =
        listOf(
            response(":status" to "200").let { head ->
                Broken("a SETTINGS frame in the body", head + listOf(0x04, 0x00), Http3ErrorCode.FRAME_UNEXPECTED)
            },
            response(":status" to "200").let { head ->
                Broken("a frame cut short by the stream's end", head + listOf(0x00, 0x05, 0x61), Http3ErrorCode.FRAME_ERROR)
            },
            Broken("DATA before HEADERS", H3Wire.data("hi"), Http3ErrorCode.FRAME_UNEXPECTED),
            Broken("a field section that does not decode", listOf(0x01, 0x03, 0x00, 0x00, 0xff), Http3ErrorCode.QPACK_DECOMPRESSION_FAILED),
        )

    @Test
    fun aBrokenFrameOnAPushStreamEndsTheConnection() =
        recordedTest {
            val promised = Broken("a PUSH_PROMISE", promiseFor("GET"), Http3ErrorCode.FRAME_UNEXPECTED)
            val inBody =
                Broken("a PUSH_PROMISE in the body", response(":status" to "200") + promised.bytes, Http3ErrorCode.FRAME_UNEXPECTED)
            for (broken in brokenFrames + promised + inBody) {
                val push = ScriptedPeer(listOf(listOf(0x01, 0x00) + broken.bytes))
                val request = ScriptedPeer(listOf(promiseFor("GET") + response(":status" to "200")))
                coroutineScope {
                    val scope =
                        FakeQuicConnection(
                            uniSinks(*clientUniIds),
                            incoming =
                                listOf(
                                    H3Wire.control(3, Http3Setting(Http3SettingId.QPACK_MAX_TABLE_CAPACITY, 0L)),
                                    peerStream(11, push),
                                ),
                            bidi = ArrayDeque(listOf(FakeStream(0, request))),
                        )
                    val connection = bootstrapClient(this, scope, TransportConfig.Default.leaked(), maxPushId = 8)
                    connection.request(get).close()
                    val taken = connection.pushes.first()
                    val e = assertFailsWith<Http3StreamException>(broken.rule) { readAll(taken.response()) }
                    assertEquals(broken.code, e.errorCode, broken.rule)
                    assertEquals(broken.code, connection.awaitConnectionError().errorCode, broken.rule)
                }
            }
        }

    /** A stream that ends inside its header is tolerated (§6.2). */
    @Test
    fun aPushStreamThatEndsBeforeItsPushIdLeavesTheConnection() =
        recordedTest {
            coroutineScope {
                val request = ScriptedPeer(listOf(response(":status" to "200")))
                val scope =
                    FakeQuicConnection(
                        uniSinks(*clientUniIds),
                        incoming =
                            listOf(
                                H3Wire.control(3, Http3Setting(Http3SettingId.QPACK_MAX_TABLE_CAPACITY, 0L)),
                                peerStream(11, ScriptedPeer(listOf(listOf(0x01, 0x40)))),
                            ),
                        bidi = ArrayDeque(listOf(FakeStream(0, request))),
                    )
                val connection = bootstrapClient(this, scope, TransportConfig.Default.leaked(), maxPushId = 8)
                connection.request(get).close()
                connection.pushes.toList()
                assertNull(connection.connectionError)
            }
        }

    @Test
    fun aBrokenFrameOnAResponseStreamEndsTheConnection() =
        recordedTest {
            for (broken in brokenFrames) {
                val request = ScriptedPeer(listOf(broken.bytes))
                coroutineScope {
                    val scope =
                        FakeQuicConnection(
                            uniSinks(*clientUniIds),
                            incoming = emptyList(),
                            bidi = ArrayDeque(listOf(FakeStream(0, request))),
                        )
                    val connection = bootstrapClient(this, scope, TransportConfig.Default.leaked(), maxPushId = 8)
                    val e = assertFailsWith<Http3StreamException>(broken.rule) { readAll(connection.request(get)) }
                    assertEquals(broken.code, e.errorCode, broken.rule)
                    assertEquals(broken.code, connection.connectionError?.errorCode, broken.rule)
                }
            }
        }

    @Test
    fun aPromiseHeldToTheRequestRulesIsTheRequestStreamsError() =
        recordedTest {
            val bad =
                listOf(
                    promiseFor("GET", "X-A" to "1") to Http3Fault.FieldNameNotLowercase::class,
                    promiseFor("GET", "x-a" to "a\u0000") to Http3Fault.InvalidFieldValue::class,
                    promiseFor("GET", "connection" to "close") to Http3Fault.ConnectionSpecificField::class,
                )
            for ((promise, expected) in bad) {
                val request = ScriptedPeer(listOf(promise + response(":status" to "200")))
                coroutineScope {
                    val scope =
                        FakeQuicConnection(
                            uniSinks(*clientUniIds),
                            incoming = emptyList(),
                            bidi = ArrayDeque(listOf(FakeStream(0, request))),
                        )
                    val connection = bootstrapClient(this, scope, TransportConfig.Default.leaked(), maxPushId = 8)
                    val e = assertFailsWith<Http3StreamException> { connection.request(get) }
                    assertEquals(expected, e.violation::class)
                    assertEquals(Http3ErrorCode.MESSAGE_ERROR, request.endedWith)
                    assertNull(connection.connectionError)
                }
            }
        }

    // --- CONNECT, server role ------------------------------------------------------------------------------------------

    private suspend fun serveConnect(vararg fields: Pair<String, String>): Pair<Boolean, ScriptedPeer> {
        var ran = false
        val peer = ScriptedPeer(listOf(H3Wire.headers(*fields)))
        coroutineScope {
            val config = TransportConfig.Default.leaked()
            val connection =
                FakeQuicConnection(
                    uniSinks(*serverUniIds),
                    incoming =
                        flow {
                            for (s in listOf(
                                H3Wire.control(2, Http3Setting(Http3SettingId.QPACK_MAX_TABLE_CAPACITY, 0L)),
                                peerStream(0, peer),
                            )) {
                                emit(s)
                            }
                        },
                )
            Http3ServerConnection(this, QuicLink(connection, config), config, 0.bytes, onRequest = {
                ran = true
                response.send(Status.Ok)
            }).serve()
            assertFalse(connection.closeErrorCode.isCompleted, "a CONNECT is never a connection error")
        }
        return ran to peer
    }

    @Test
    fun aPlainConnectIsAnswered501_notRejectedAsMalformed() =
        recordedTest {
            val (ran, peer) = serveConnect(":method" to "CONNECT", ":authority" to "target.test:443")
            assertFalse(ran, "this server is no proxy: the handler never sees a CONNECT")
            assertNull(peer.endedWith, "a well-formed CONNECT is answered, not reset")
            assertTrue(peer.written.isNotEmpty(), "the 501 was written")
        }

    @Test
    fun aConnectWithoutAuthorityIsAMessageError() =
        recordedTest {
            val (ran, peer) = serveConnect(":method" to "CONNECT")
            assertFalse(ran)
            assertEquals(Http3ErrorCode.MESSAGE_ERROR, peer.endedWith)
        }

    @Test
    fun aConnectWithSchemeOrPathIsAMessageError() =
        recordedTest {
            for (extra in listOf(":scheme" to "https", ":path" to "/")) {
                val (ran, peer) = serveConnect(":method" to "CONNECT", ":authority" to "t.test:443", extra)
                assertFalse(ran, extra.first)
                assertEquals(Http3ErrorCode.MESSAGE_ERROR, peer.endedWith, extra.first)
            }
        }
}

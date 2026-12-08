package com.ditchoom.socket.http3

import com.ditchoom.socket.TransportConfig
import com.ditchoom.socket.http3.codec.Http3ErrorCode
import com.ditchoom.socket.http3.codec.Http3Fault
import com.ditchoom.socket.http3.codec.Http3Frame
import com.ditchoom.socket.http3.codec.Http3Request
import com.ditchoom.socket.http3.codec.Http3Setting
import com.ditchoom.socket.http3.codec.Http3SettingId
import com.ditchoom.socket.http3.codec.Http3StreamException
import com.ditchoom.socket.http3.codec.Http3Violation
import com.ditchoom.socket.http3.codec.QpackHeaderField
import com.ditchoom.socket.testkit.flight.recordedTest
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlin.reflect.KClass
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

    private val get = Http3Request(method = "GET", authority = "h.test", path = "/")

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
        while (true) total += (response.nextBodyChunk() ?: break).remaining()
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
                        val connection = bootstrapClient(this, scope, TransportConfig(), maxPushId = 8)
                        connection.request(get).close()
                        val promised = connection.pushes.first()
                        assertEquals(row.method, promised.promisedRequest.method, row.rule)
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
                    val connection = bootstrapClient(this, scope, TransportConfig(), maxPushId = 8)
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
            val config = TransportConfig()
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
            Http3ServerConnection(this, QuicLink(connection, config), config, 0, onRequest = { ran = true }).serve()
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

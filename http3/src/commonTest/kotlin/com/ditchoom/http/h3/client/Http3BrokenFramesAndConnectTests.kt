package com.ditchoom.http.h3.client

import com.ditchoom.buffer.bytes
import com.ditchoom.http.Authority
import com.ditchoom.http.Method
import com.ditchoom.http.RequestTarget
import com.ditchoom.http.Status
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
 * RFC 9114 §4.1, §7.1, §7.2 and §4.4: what a frame on a response stream gets wrong is the connection's error (a PUSH_PROMISE
 * included, since this client grants no push, §7.2.5), and a CONNECT is no message this server serves, malformed or not.
 */
class Http3BrokenFramesAndConnectTests {
    /** wasm's linear memory is not garbage collected: the buffers the fixtures took go back when each test is over. */
    @AfterTest
    fun giveBackFixtureBuffers() = FixtureBuffers.releaseAll()

    private fun response(vararg fields: Pair<String, String>) = H3Wire.headers(*fields)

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

    private suspend fun readAll(response: Http3Response): Int {
        var total = 0
        response.body.readEach {
            total += remaining
            skip()
        }
        return total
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
            // §7.2.5: a push id above the maximum granted is H3_ID_ERROR; this client sends no MAX_PUSH_ID, so none is granted.
            Broken("a PUSH_PROMISE before the HEADERS", promiseFor("GET") + response(":status" to "200"), Http3ErrorCode.ID_ERROR),
            Broken("a PUSH_PROMISE in the body", response(":status" to "200") + promiseFor("GET"), Http3ErrorCode.ID_ERROR),
        )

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
                    val connection = bootstrapClient(this, scope, TransportConfig.Default.leaked())
                    val e = assertFailsWith<Http3StreamException>(broken.rule) { readAll(connection.request(get)) }
                    assertEquals(broken.code, e.errorCode, broken.rule)
                    assertEquals(broken.code, connection.connectionError?.errorCode, broken.rule)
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

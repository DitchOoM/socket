package com.ditchoom.http.h3

import com.ditchoom.buffer.bytes
import com.ditchoom.http.Authority
import com.ditchoom.http.Method
import com.ditchoom.http.RequestTarget
import com.ditchoom.http.Status
import com.ditchoom.http.h3.client.Http3Request
import com.ditchoom.http.h3.server.Http3ServerConnection
import com.ditchoom.http.h3.server.h3Response
import com.ditchoom.leakkit.leaked
import com.ditchoom.testkit.flight.recordedTest
import com.ditchoom.testshared.FixtureBuffers
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.flow
import kotlin.reflect.KClass
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * RFC 9114 §10.3: a field a peer would refuse, or an HTTP/1.1 hop would take for a second message, is not sent: it is
 * refused before anything reaches the stream, in both roles, and the connection carries on.
 */
class Http3SendableFieldTests {
    @AfterTest
    fun giveBackFixtureBuffers() = FixtureBuffers.releaseAll()

    private val bad: List<Pair<QpackHeaderField, KClass<out Http3Violation>>> =
        listOf(
            QpackHeaderField("x-a", "a\r\nx-injected: 1") to Http3Violation.Fields.InvalidFieldValue::class,
            QpackHeaderField("x-a", "a\u0000b") to Http3Violation.Fields.InvalidFieldValue::class,
            QpackHeaderField("x-a", " a") to Http3Violation.Fields.InvalidFieldValue::class,
            QpackHeaderField("x-a", "a\t") to Http3Violation.Fields.InvalidFieldValue::class,
            QpackHeaderField("X-A", "1") to Http3Violation.Fields.FieldNameNotLowercase::class,
            QpackHeaderField("x a", "1") to Http3Violation.Fields.InvalidFieldName::class,
            QpackHeaderField("x:a", "1") to Http3Violation.Fields.InvalidFieldName::class,
            QpackHeaderField("", "1") to Http3Violation.Fields.InvalidFieldName::class,
        )

    private val requestHead =
        listOf(
            QpackHeaderField(":method", "GET"),
            QpackHeaderField(":scheme", "https"),
            QpackHeaderField(":authority", "h.test"),
            QpackHeaderField(":path", "/"),
        )

    private val get = Http3Request(method = Method.Get, authority = Authority("h.test"), path = RequestTarget("/"))

    @Test
    fun theClientRefusesToSendWhatTheServerWouldRefuse() =
        recordedTest {
            val peer = ScriptedPeer(listOf(H3Wire.headers(":status" to "200")))
            coroutineScope {
                val scope = FakeQuicConnection(uniSinks(*clientUniIds), bidi = ArrayDeque(listOf(FakeStream(0, peer))))
                val connection = bootstrapClient(this, scope, TransportConfig.Default.leaked())
                for ((field, expected) in bad) {
                    val e =
                        assertFailsWith<Http3StreamException>(
                            "${field.name}=${field.value}",
                        ) { connection.request(get.withHeaders(rawFieldsOf(field.name to field.value))) }
                    assertEquals(expected, e.violation::class, "${field.name}=${field.value}")
                }
                // An empty path cannot be built any more: RequestTarget refuses it before a request exists.
                assertTrue(peer.written.isEmpty(), "nothing of a refused request reached the stream")
                // The connection is unharmed: a clean request goes out on it.
                connection.request(get).close()
                assertTrue(peer.written.isNotEmpty())
            }
        }

    @Test
    fun theServerRefusesToSendWhatTheClientWouldRefuse() =
        recordedTest {
            val failures = mutableListOf<Http3Violation>()
            val done = CompletableDeferred<Unit>()
            val peer = ScriptedPeer(listOf(H3Wire.headers(requestHead)))
            coroutineScope {
                val config = TransportConfig.Default.leaked()
                val connection =
                    FakeQuicConnection(
                        uniSinks(*serverUniIds),
                        incoming = flow { for (s in listOf(H3Wire.control(2), peerStream(0, peer))) emit(s) },
                    )
                Http3ServerConnection(this, QuicLink(connection, config), config.inCallersSteps(), 0.bytes, onRequest = {
                    for ((field, _) in bad) {
                        try {
                            h3Response.sendHeaders(Status(200), rawFieldsOf(field.name to field.value))
                        } catch (e: Http3StreamException) {
                            failures += e.violation
                        }
                    }
                    assertTrue(peer.written.isEmpty(), "nothing of a refused response reached the stream")
                    try {
                        h3Response.sendHeaders(Status(200))
                        h3Response.finish(rawFieldsOf("x-t" to "a\nb"))
                    } catch (e: Http3StreamException) {
                        failures += e.violation
                    }
                    done.complete(Unit)
                    h3Response.reset(Http3ErrorCode.NO_ERROR)
                }).serve()
            }
            assertTrue(done.isCompleted)
            assertEquals(bad.map { it.second } + Http3Violation.Fields.InvalidFieldValue::class, failures.map { it::class })
            assertTrue(peer.written.isNotEmpty(), "the clean HEADERS that followed the refusals was sent")
        }
}

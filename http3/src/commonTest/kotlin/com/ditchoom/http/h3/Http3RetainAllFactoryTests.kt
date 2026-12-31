@file:OptIn(com.ditchoom.io.InternalIoApi::class, com.ditchoom.transport.InternalSocketApi::class)

package com.ditchoom.http.h3

import com.ditchoom.buffer.MiB
import com.ditchoom.http.Authority
import com.ditchoom.http.Method
import com.ditchoom.http.RequestTarget
import com.ditchoom.http.Status
import com.ditchoom.http.h3.client.Http3Request
import com.ditchoom.http.h3.server.Http3ServerOptions
import com.ditchoom.http.h3.server.serveHttp3
import com.ditchoom.io.KeptBytes
import com.ditchoom.io.retainAll
import com.ditchoom.leakkit.leaked
import com.ditchoom.outcome.orReturn
import com.ditchoom.testkit.flight.recordedTest
import com.ditchoom.testshared.FixtureBuffers
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds

/**
 * An HTTP/3 body's pieces are the QUIC stream's own memory and are not handed over, so [retainAll] copies each piece once. That
 * copy is transport memory, so it comes from the connection's injected factory and goes back to it on close: one allocation a
 * piece from that factory, none from any other. Each piece here has a size no other buffer of the connection has (the peer's
 * wire chunks come from the fixtures' own memory), so its allocations are told apart from the connection's own.
 */
class Http3RetainAllFactoryTests {
    @AfterTest
    fun giveBackFixtureBuffers() = FixtureBuffers.releaseAll()

    private val sizes = listOf(1001, 1002, 1003, 1004, 1005)

    private fun data(size: Int) = H3Wire.data("x".repeat(size))

    private fun assertOnePieceEach(
        connection: TrackingBuffers,
        other: TrackingBuffers,
        who: String,
    ) {
        for (size in sizes) {
            assertEquals(
                1,
                connection.allocationsOfSize(size).size,
                "$who: the $size-byte piece was copied once, from the connection's factory",
            )
            assertEquals(0, other.allocationsOfSize(size).size, "$who: no copy from any other factory")
        }
        assertTrue(connection.live.isEmpty(), "$who: every buffer is back after close:\n${connection.describeLive()}")
    }

    @Test
    fun aClientBodyIsKeptOnePieceAtATimeFromTheConnectionsFactory() =
        recordedTest {
            val connectionMemory = TrackingBuffers()
            val other = TrackingBuffers()
            val response = listOf(H3Wire.headers(":status" to "200")) + sizes.map(::data)
            val quic =
                FakeQuicConnection(
                    uniSinks(*clientUniIds),
                    incoming = emptyList(),
                    bidi =
                        ArrayDeque(
                            listOf(FakeStream(0, ScriptedPeer(response))),
                        ),
                    bufferFactory = connectionMemory,
                )
            val config = TransportConfig.Default.leaked().withBufferFactory(other)
            runHttp3Client(QuicLink(quic, config), config) {
                val response = request(Http3Request(method = Method.Get, authority = Authority("h.test"), path = RequestTarget("/")))
                try {
                    val kept: KeptBytes = response.body.retainAll(64.MiB).orReturn { throw AssertionError("body: $it") }
                    assertEquals(sizes.sum().toLong(), kept.size.inWholeBytes)
                    kept.close()
                } finally {
                    response.close()
                }
            }
            quic.dropKept()
            assertOnePieceEach(connectionMemory, other, "client")
        }

    @Test
    fun aServerRequestBodyIsKeptOnePieceAtATimeFromTheConnectionsFactory() =
        recordedTest {
            val connectionMemory = TrackingBuffers()
            val other = TrackingBuffers()
            val control = H3Wire.control(2, connectionMemory, Http3Setting(Http3SettingId.QPACK_MAX_TABLE_CAPACITY, 0L))
            val requestWire =
                H3Wire.headers(":method" to "POST", ":scheme" to "https", ":authority" to "h.test", ":path" to "/") + sizes.flatMap(::data)
            val quic =
                FakeQuicConnection(
                    uniSinks(*serverUniIds),
                    incoming =
                        flow {
                            listOf(control, peerStream(0, ScriptedPeer(listOf(requestWire))))
                                .forEach { emit(it) }
                        },
                    bufferFactory = connectionMemory,
                )
            val config = TransportConfig.Default.leaked().withBufferFactory(other)
            withTimeoutOrNull(500.milliseconds) {
                serveHttp3(QuicLink(quic, config), config.inCallersSteps(), Http3ServerOptions.Default) {
                    request.body
                        .retainAll(64.MiB)
                        .orReturn { throw AssertionError("body: $it") }
                        .close()
                    respond(h3Head(Status(200)))
                }
            }
            quic.dropKept()
            assertOnePieceEach(connectionMemory, other, "server")
        }
}

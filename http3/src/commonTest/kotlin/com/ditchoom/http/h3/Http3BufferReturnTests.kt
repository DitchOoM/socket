@file:OptIn(com.ditchoom.io.InternalIoApi::class, com.ditchoom.transport.InternalSocketApi::class)

package com.ditchoom.http.h3

import com.ditchoom.buffer.MiB
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.http.Authority
import com.ditchoom.http.Method
import com.ditchoom.http.RequestTarget
import com.ditchoom.http.Status
import com.ditchoom.http.h3.OwnedStream
import com.ditchoom.http.h3.client.Http3Request
import com.ditchoom.http.h3.server.Http3ServerOptions
import com.ditchoom.http.h3.server.h3Response
import com.ditchoom.http.h3.server.serveHttp3
import com.ditchoom.io.Deadline
import com.ditchoom.io.WriteResult
import com.ditchoom.io.retainAll
import com.ditchoom.leakkit.leaked
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import com.ditchoom.outcome.orReturn
import com.ditchoom.testkit.flight.recordedTest
import com.ditchoom.testshared.FixtureBuffers
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

/**
 * Every buffer an HTTP/3 connection allocates is freed by the time its role has returned, however the connection's
 * streams ended. A wasm linear buffer and a native allocation are never garbage collected, so a buffer the connection
 * keeps is gone for good: the JVM and JS collectors hide the same leak.
 */
class Http3BufferReturnTests {
    @AfterTest
    fun giveBackFixtureBuffers() = FixtureBuffers.releaseAll()

    private val okResponse = H3Wire.headers(":status" to "200") + H3Wire.data("hello")
    private val badResponse = H3Wire.headers(":status" to "200", "connection" to "close")
    private val okRequest =
        H3Wire.headers(":method" to "GET", ":scheme" to "https", ":authority" to "h.test", ":path" to "/") + H3Wire.data("hello")
    private val badRequest =
        H3Wire.headers(":method" to "GET", ":scheme" to "https", ":authority" to "h.test", ":path" to "/", "connection" to "close")

    private fun <T> List<T>.cutInTheMiddle(): List<List<T>> = listOf(take(size / 2), drop(size / 2))

    /** A peer stream whose read never answers: the connection's side is waiting on it when the connection ends. */
    private class SilentPeer : OwnedStream {
        override val isOpen: Boolean get() = true
        override val readPolicy: Deadline = Deadline.Within(Duration.INFINITE)
        override val writePolicy: Deadline = Deadline.Within(Duration.INFINITE)

        override suspend fun read(deadline: Duration): Outcome<ReadBuffer, Failure> = awaitCancellation()

        override suspend fun writeAvailable(
            buffer: ReadBuffer,
            deadline: Duration,
        ): WriteResult = WriteResult.Wrote.of(buffer.remaining(), 0)

        override suspend fun close() = Unit
    }

    private fun assertAllFreed(
        label: String,
        tracker: TrackingBuffers,
    ) {
        assertTrue(tracker.allocations > 0, "$label: the connection allocated nothing, so the test measures nothing")
        assertTrue(
            tracker.live.isEmpty(),
            "$label: ${tracker.live.size} of ${tracker.allocations} buffers never freed:\n${tracker.describeLive()}",
        )
    }

    private suspend fun client(
        label: String,
        pendingRead: Boolean = false,
        peer: (TrackingBuffers) -> OwnedStream,
    ) {
        val tracker = TrackingBuffers()
        val connection =
            FakeQuicConnection(
                uniSinks(*clientUniIds),
                incoming = emptyList(),
                bidi = ArrayDeque(listOf(FakeStream(0, peer(tracker)))),
                bufferFactory = tracker,
            )
        val config = TransportConfig.Default.leaked()
        val role: suspend () -> Unit = {
            runHttp3Client(QuicLink(connection, config), config) {
                try {
                    val response = request(Http3Request(method = Method.Get, authority = Authority("h.test"), path = RequestTarget("/")))
                    try {
                        response.body
                            .retainAll(64.MiB)
                            .orReturn { throw AssertionError("body: $it") }
                            .use { it.contiguous() }
                            .freeIfNeeded()
                    } finally {
                        response.close()
                    }
                } catch (_: Http3StreamException) {
                }
            }
        }
        if (pendingRead) withTimeoutOrNull(200.milliseconds) { role() } else role()
        connection.dropKept()
        assertAllFreed("client $label", tracker)
    }

    private suspend fun server(
        label: String,
        peer: (TrackingBuffers) -> OwnedStream,
    ) {
        val tracker = TrackingBuffers()
        val control = H3Wire.control(2, tracker, Http3Setting(Http3SettingId.QPACK_MAX_TABLE_CAPACITY, 0L))
        val connection =
            FakeQuicConnection(
                uniSinks(*serverUniIds),
                incoming = flow { listOf(control, peerStream(0, peer(tracker))).forEach { emit(it) } },
                bufferFactory = tracker,
            )
        val config = TransportConfig.Default.leaked()
        withTimeoutOrNull(500.milliseconds) {
            serveHttp3(QuicLink(connection, config), config.inCallersSteps(), Http3ServerOptions.Default) {
                try {
                    request.body
                        .retainAll(64.MiB)
                        .orReturn { throw AssertionError("body: $it") }
                        .use { it.contiguous() }
                        .freeIfNeeded()
                    respond(h3Head(Status(200)))
                } catch (_: Http3StreamException) {
                    h3Response.reset(Http3ErrorCode.MESSAGE_ERROR)
                }
            }
        }
        connection.dropKept()
        assertAllFreed("server $label", tracker)
    }

    @Test
    fun anOrdinaryExchangeReturnsEveryBuffer() =
        recordedTest {
            client("ordinary") { ScriptedPeer(listOf(okResponse), chunks = it) }
            server("ordinary") { ScriptedPeer(listOf(okRequest), chunks = it) }
        }

    @Test
    fun aMessageRefusedInTheMiddleReturnsEveryBuffer() =
        recordedTest {
            client("malformed") { ScriptedPeer(badResponse.cutInTheMiddle(), chunks = it) }
            server("malformed") { ScriptedPeer(badRequest.cutInTheMiddle(), chunks = it) }
        }

    @Test
    fun aPeerResetReturnsEveryBuffer() =
        recordedTest {
            client("reset") { ScriptedPeer(listOf(okResponse.take(5)), PeerEnd.Reset(0x10c), chunks = it) }
            server("reset") { ScriptedPeer(listOf(okRequest.take(5)), PeerEnd.Reset(0x10c), chunks = it) }
        }

    @Test
    fun aCloseWhileAReadIsPendingReturnsEveryBuffer() =
        recordedTest {
            client("pending", pendingRead = true) { SilentPeer() }
            server("pending") { SilentPeer() }
        }
}

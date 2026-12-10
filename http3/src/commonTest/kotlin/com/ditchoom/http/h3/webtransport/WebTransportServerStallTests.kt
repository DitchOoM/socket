package com.ditchoom.http.h3.webtransport

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.buffer.pool.ThreadingMode
import com.ditchoom.http.h3.Disposition
import com.ditchoom.http.h3.Http3ErrorCode
import com.ditchoom.http.h3.StalledStream
import com.ditchoom.http.h3.outstanding
import com.ditchoom.http.h3.peerStream
import com.ditchoom.testkit.flight.recordedTest
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.test.advanceTimeBy
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.time.Duration.Companion.seconds

/**
 * Layer 1, three of the server's 4.x fake-rig ports (design §1.2): with WebTransport on, a client stream that stops
 * inside its head is abandoned by name at the head deadline (RFC 9114 §4.1.1), what it kept goes back to the pool, and the
 * connection serves on. The fourth, a stream for an unknown session, is CHANGED and lives in [WebTransportServerRoutingTests].
 */
class WebTransportServerStallTests {
    private val cancelled = Disposition.Reset(Http3ErrorCode.REQUEST_CANCELLED)

    @Test
    fun aStalledClientBidiStreamIsAbandonedByName_andTheConnectionSurvives() =
        recordedTest {
            val path = CompletableDeferred<String>()
            val rig =
                serverRig(
                    onRequest = {
                        path.complete(request.path)
                        response.send(200)
                    },
                )
            val stalled = StalledStream(emptyList()) // opened, then silent: the 0x41 look waits for its first varint
            rig.arrive(peerStream(0, stalled))
            advanceTimeBy(16.seconds)

            assertEquals(cancelled, stalled.disposition)
            rig.arrive(peerStream(4, StalledStream(getRequest())))
            assertEquals("/", path.await(), "the connection serves a request after the stalled stream was abandoned")
            assertFalse(rig.connection.closeErrorCode.isCompleted, "one stalled stream is not a connection error")
            rig.end()
        }

    @Test
    fun webTransport_bidiStreamStallingInsideItsSessionId_isResetAndReleasesItsProcessor() =
        recordedTest {
            val chunks = BufferPool(threadingMode = ThreadingMode.MultiThreaded, factory = BufferFactory.Default)
            val rig = serverRig()
            // Signal 0x41 (varint 0x40 0x41), then 0x40: the first byte of a two-byte session id, then silence.
            val stalled = StalledStream(listOf(0x40, 0x41, 0x40), chunks = chunks)
            rig.arrive(peerStream(0, stalled))
            advanceTimeBy(16.seconds)

            assertEquals(0, chunks.outstanding())
            assertEquals(cancelled, stalled.disposition)
            assertFalse(rig.connection.closeErrorCode.isCompleted)
            rig.end()
        }

    @Test
    fun webTransport_uniStreamStallingInsideItsSessionId_isResetAndReleasesItsProcessor() =
        recordedTest {
            val chunks = BufferPool(threadingMode = ThreadingMode.MultiThreaded, factory = BufferFactory.Default)
            val rig = serverRig()
            // Type 0x54 (varint 0x40 0x54), then 0x40: the first byte of a two-byte session id, then silence.
            val stalled = StalledStream(listOf(0x40, 0x54, 0x40), chunks = chunks)
            rig.arrive(peerStream(2, stalled))
            advanceTimeBy(16.seconds)

            assertEquals(0, chunks.outstanding())
            assertEquals(cancelled, stalled.disposition)
            assertFalse(rig.connection.closeErrorCode.isCompleted)
            rig.end()
        }
}

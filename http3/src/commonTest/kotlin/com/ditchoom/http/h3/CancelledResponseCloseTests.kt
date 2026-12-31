@file:OptIn(
    ExperimentalCoroutinesApi::class,
    com.ditchoom.io.InternalIoApi::class,
    com.ditchoom.sansio.ExperimentalSansIoApi::class,
    com.ditchoom.transport.InternalSocketApi::class,
)

package com.ditchoom.http.h3

import com.ditchoom.buffer.bytes
import com.ditchoom.http.Responded
import com.ditchoom.http.Status
import com.ditchoom.http.StatusNotAllowedHere
import com.ditchoom.http.h3.server.Http3ServerConnection
import com.ditchoom.http.h3.server.Http3ServerOptions
import com.ditchoom.leakkit.leaked
import com.ditchoom.quic.QuicIncomingStream
import com.ditchoom.quic.QuicSendStream
import com.ditchoom.testkit.flight.recordedTest
import com.ditchoom.testkit.virtualClocks
import com.ditchoom.testshared.FixtureBuffers
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * A request that is cancelled while the end of its response goes out ends as an abandoned request: its stream is reset with
 * `H3_REQUEST_CANCELLED`, as for a handler that was cancelled. A close that swallowed the cancellation left the FIN's fate unknown and told the
 * client nothing.
 */
class CancelledResponseCloseTests {
    @AfterTest
    fun giveBackFixtureBuffers() = FixtureBuffers.releaseAll()

    private fun TestScope.config(): TransportConfig =
        TransportConfig.Default
            .leaked()
            .withClocks(testScheduler.virtualClocks())
            .withWorkers(StandardTestDispatcher(testScheduler))

    private val get = listOf(":method" to "GET", ":scheme" to "https", ":authority" to "h.test", ":path" to "/")

    private fun open(vararg streams: QuicIncomingStream) =
        flow {
            for (stream in streams) emit(stream)
            awaitCancellation()
        }

    @Test
    fun aRequestCancelledWhileItsEndGoesOutIsResetAsCancelled() =
        recordedTest {
            val config = config()
            val request = ScriptedPeer(listOf(H3Wire.headers(*get.toTypedArray())))
            val stream = FakeStream(0, request, config.clock)
            val finish = CompletableDeferred<Unit>()
            stream.send.finishGate = finish
            val sinks = ArrayDeque<QuicSendStream>(serverUniIds.map { FakeSend(it, ScriptedPeer(emptyList())) })
            val encoder = ScriptedPeer(emptyList(), PeerEnd.Fin)
            val connection = FakeQuicConnection(sinks, open(peerStream(6, encoder, config.clock), stream))
            coroutineScope {
                val serving =
                    launch {
                        Http3ServerConnection(this, QuicLink(connection, config), config, 4096.bytes, {
                            // The handler returns with nothing answered: the connection ends the response, which sends the FIN.
                            Responded.NotSent(StatusNotAllowedHere(Status(200)))
                        }, waits = Http3ServerOptions.Default).serve()
                    }
                stream.send.finishReached.await()
                runCurrent()
                assertEquals(null, request.resetCode, "nothing was reset before the cancel")
                serving.cancel()
                runCurrent()
            }
            assertEquals(
                Http3ErrorCode.REQUEST_CANCELLED,
                request.resetCode,
                "the abandoned request is reset, not left with a FIN that may or may not have left",
            )
        }
}

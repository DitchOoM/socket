@file:OptIn(com.ditchoom.transport.InternalSocketApi::class, com.ditchoom.io.InternalIoApi::class)

package com.ditchoom.http.pipebuf

import com.ditchoom.buffer.writeText
import com.ditchoom.http.HttpVersion
import com.ditchoom.http.Responded
import com.ditchoom.http.ResponseHead
import com.ditchoom.http.Status
import com.ditchoom.http.h2.H2ServerSettings
import com.ditchoom.http.h2.client.Http2Peer
import com.ditchoom.http.h2.server.Http2ClientPeer
import com.ditchoom.http.h2.server.Http2ServerExchange
import com.ditchoom.http.h2.server.serveHttp2
import com.ditchoom.http.server.HttpServerOptions
import com.ditchoom.http.serving.withDispatcher
import com.ditchoom.http.serving.withHttp2
import com.ditchoom.io.write
import com.ditchoom.sansio.Fields
import com.ditchoom.sansio.LinkInfo
import com.ditchoom.sansio.testkit.VirtualClock
import com.ditchoom.sansio.testkit.VirtualTransport
import com.ditchoom.transport.ConnectionScope
import com.ditchoom.transport.Shutdown
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlin.coroutines.cancellation.CancellationException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** What one HTTP/2 server stream holds of its memory once it ended, by how it ended (see [Http2ClientStreamBufferTest]). */
@OptIn(ExperimentalCoroutinesApi::class)
class Http2ServerStreamBufferTest {
    private val ok = ResponseHead(Status.Ok, HttpVersion.Http2, Fields.Empty)
    private val onePlace = HttpServerOptions.Default.withHttp2(H2ServerSettings.Default.withMaxConcurrentStreams(1))

    private enum class How { Return, Throw, Cancel, Hold }

    private suspend fun run(
        kind: MemoryKind,
        staged: Boolean,
        how: How,
        end: (Http2ClientPeer, com.ditchoom.sansio.testkit.MachineHarness) -> Unit,
    ): Pair<Long, Long> {
        val memory = MemoryUnderTest(kind)
        val net = VirtualTransport(VirtualClock(), LinkInfo.ByteStream, 1 shl 20, memory.given)
        val owner = ConnectionScope(CoroutineScope(SupervisorJob()), TransportConfig.Default.withEndWork(Dispatchers.Unconfined))
        val handler: suspend Http2ServerExchange.() -> Responded = {
            respond(ok) {
                if (staged) write { writeText("one") }
                when (how) {
                    How.Return -> Unit
                    How.Throw -> error("handler failed")
                    How.Cancel -> throw CancellationException("cancelled")
                    How.Hold -> awaitCancellation()
                }
            }
        }
        CoroutineScope(Dispatchers.Unconfined).launch {
            owner.serveHttp2(net, onePlace.withDispatcher(Dispatchers.Unconfined), handler)
        }
        val link = net.open()
        val peer = Http2ClientPeer(link)
        peer.hello()
        peer.request(1, "POST", end = false)
        peer.frames()
        end(peer, link)
        peer.frames()
        val afterStream = memory.held()
        owner.shutdown(Shutdown.Immediate)
        return afterStream to memory.held()
    }

    private suspend fun measure(
        kind: MemoryKind,
        ending: String,
        how: How,
        streamOverAtOnce: Boolean = true,
        end: (Http2ClientPeer, com.ditchoom.sansio.testkit.MachineHarness) -> Unit,
    ) {
        val withWrite = run(kind, true, how, end)
        val control = run(kind, false, how, end)
        assertEquals(0L, withWrite.second - control.second, "$kind $ending: what the write left out after the connection ended")
        if (kind == MemoryKind.Pool) {
            assertTrue(withWrite.first - control.first <= 0L, "$kind $ending: what the write left out after the stream ended")
        } else if (streamOverAtOnce) {
            assertEquals(0L, withWrite.first - control.first, "$kind $ending: what the write left out after the stream ended")
        }
    }

    private val finishRequest: (Http2ClientPeer, com.ditchoom.sansio.testkit.MachineHarness) -> Unit = { p, _ -> p.data(1, "", end = true) }

    @Test fun finishedPlain() = runTest { measure(MemoryKind.Plain, "finished", How.Return, end = finishRequest) }

    @Test fun finishedPool() = runTest { measure(MemoryKind.Pool, "finished", How.Return, end = finishRequest) }

    @Test fun handlerThrownPlain() = runTest { measure(MemoryKind.Plain, "handler thrown", How.Throw, end = finishRequest) }

    @Test fun handlerThrownPool() = runTest { measure(MemoryKind.Pool, "handler thrown", How.Throw, end = finishRequest) }

    @Test fun cancelledPlain() = runTest { measure(MemoryKind.Plain, "cancelled", How.Cancel, end = finishRequest) }

    @Test fun cancelledPool() = runTest { measure(MemoryKind.Pool, "cancelled", How.Cancel, end = finishRequest) }

    @Test fun resetByPeerPlain() =
        runTest {
            measure(MemoryKind.Plain, "reset by peer", How.Hold, streamOverAtOnce = false) { p, _ -> p.rst(1, Http2Peer.CANCEL) }
        }

    @Test fun resetByPeerPool() =
        runTest {
            measure(MemoryKind.Pool, "reset by peer", How.Hold, streamOverAtOnce = false) { p, _ -> p.rst(1, Http2Peer.CANCEL) }
        }

    @Test fun connectionLostPlain() = runTest { measure(MemoryKind.Plain, "connection lost", How.Hold) { _, l -> l.lose() } }

    @Test fun connectionLostPool() = runTest { measure(MemoryKind.Pool, "connection lost", How.Hold) { _, l -> l.lose() } }
}

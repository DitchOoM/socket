@file:OptIn(com.ditchoom.transport.InternalSocketApi::class, com.ditchoom.io.InternalIoApi::class)

package com.ditchoom.http.pipebuf

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.writeText
import com.ditchoom.http.FieldList
import com.ditchoom.http.HttpVersion
import com.ditchoom.http.Method
import com.ditchoom.http.Origin
import com.ditchoom.http.RequestHead
import com.ditchoom.http.RequestTarget
import com.ditchoom.http.h2.H2Code
import com.ditchoom.http.h2.H2StreamCode
import com.ditchoom.http.h2.client.Http2Connection
import com.ditchoom.http.h2.client.Http2Options
import com.ditchoom.http.h2.client.Http2Peer
import com.ditchoom.http.h2.client.connectHttp2
import com.ditchoom.http.h2.client.endAsTheServerDoes
import com.ditchoom.io.readEach
import com.ditchoom.io.write
import com.ditchoom.sansio.LinkInfo
import com.ditchoom.sansio.testkit.VirtualClock
import com.ditchoom.sansio.testkit.VirtualTransport
import com.ditchoom.testkit.ownerOnTheTest
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * What one HTTP/2 client stream holds of its memory once it ended, by how it ended: each test writes one builder write (which takes a
 * run from the stream's staging), ends the stream one way, and says what the memory under it still holds, on a plain factory and on a
 * real pool over the counting factory.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class Http2ClientStreamBufferTest {
    private val example = Origin.Https("example.test")

    private fun request(): RequestHead =
        RequestHead(Method.Post, RequestTarget("/u"), HttpVersion.Http2, FieldList(BufferFactory.managed()))

    private class Rig(
        val owner: com.ditchoom.transport.ConnectionScope,
        val peer: Http2Peer,
        val link: com.ditchoom.sansio.testkit.MachineHarness,
        val connection: Http2Connection,
    )

    private suspend fun TestScope.connected(
        memory: MemoryUnderTest,
        window: Long? = null,
    ): Rig {
        val net = VirtualTransport(VirtualClock(), LinkInfo.ByteStream, 1 shl 20, memory.given)
        val owner = ownerOnTheTest()
        val connecting = async { owner.connectHttp2(net, example, Http2Options.Default.withDispatcher(Dispatchers.Unconfined)) }
        runCurrent()
        val link = net.open()
        val peer = Http2Peer(link)
        if (window == null) peer.hello() else peer.hello(Http2Peer.SETTINGS_INITIAL_WINDOW_SIZE to window)
        return Rig(owner, peer, link, connecting.await().fold({ it }, { fail("connect: $it") }))
    }

    private suspend fun TestScope.measure(
        kind: MemoryKind,
        ending: String,
        window: Long? = null,
        streamOverAtOnce: Boolean = false,
        end: suspend TestScope.(Rig, com.ditchoom.http.h2.client.Http2Exchange) -> Unit,
    ) {
        val withWrite = run(kind, window, true, end)
        val control = run(kind, window, false, end)
        // A pool takes its runs back, whatever the ending. A plain factory must hold nothing for good: at the latest when the connection ends.
        assertEquals(0L, withWrite.second - control.second, "$kind $ending: what the write left out after the connection ended")
        // A call the app closes (a response read to its end) is over for the connection at once; one that ended with no response to close
        // (reset by us or by the peer, cancelled) keeps at most the connection's idle run until the connection ends.
        if (kind == MemoryKind.Pool) {
            // A pool keeps its idle runs on purpose; none is left out.
            assertTrue(withWrite.first - control.first <= 0L, "$kind $ending: what the write left out after the stream ended")
        } else if (streamOverAtOnce) {
            assertEquals(0L, withWrite.first - control.first, "$kind $ending: what the write left out after the stream ended")
        }
    }

    private suspend fun TestScope.run(
        kind: MemoryKind,
        window: Long?,
        staged: Boolean,
        end: suspend TestScope.(Rig, com.ditchoom.http.h2.client.Http2Exchange) -> Unit,
    ): Pair<Long, Long> {
        stagedNow = staged
        val memory = MemoryUnderTest(kind)
        val rig = connected(memory, window)
        val exchange = rig.connection.open(request()).fold({ it }, { fail("open: $it") })
        if (staged && window == null) exchange.body.write { writeText("one") }.fold({ }, { fail("write: $it") })
        end(rig, exchange)
        runCurrent()
        val afterStream = memory.held()
        if (rig.link.isEnded) {
            rig.owner.shutdown()
        } else {
            endAsTheServerDoes(rig.owner, rig.peer)
        }
        runCurrent()
        return afterStream to memory.held()
    }

    @Test fun finishedPlain() = runTest { measure(MemoryKind.Plain, "finished", streamOverAtOnce = true) { r, x -> finished(r, x) } }

    @Test fun finishedPool() = runTest { measure(MemoryKind.Pool, "finished", streamOverAtOnce = true) { r, x -> finished(r, x) } }

    private suspend fun finished(
        rig: Rig,
        exchange: com.ditchoom.http.h2.client.Http2Exchange,
    ) {
        exchange.body.closeWrite().fold({ }, { fail("closeWrite: $it") })
        rig.peer.head(1, 200)
        rig.peer.data(1, "ok", end = true)
        val response = exchange.response().fold({ it }, { fail("response: $it") })
        response.body.readEach { readString() }
        response.close()
    }

    @Test fun resetByUsPlain() = runTest { measure(MemoryKind.Plain, "reset by us") { _, x -> x.reset(H2StreamCode(H2Code.Cancel)) } }

    @Test fun resetByUsPool() = runTest { measure(MemoryKind.Pool, "reset by us") { _, x -> x.reset(H2StreamCode(H2Code.Cancel)) } }

    @Test fun resetByPeerPlain() = runTest { measure(MemoryKind.Plain, "reset by peer") { r, _ -> r.peer.rst(1, Http2Peer.CANCEL) } }

    @Test fun resetByPeerPool() = runTest { measure(MemoryKind.Pool, "reset by peer") { r, _ -> r.peer.rst(1, Http2Peer.CANCEL) } }

    @Test fun connectionLostPlain() = runTest { measure(MemoryKind.Plain, "connection lost") { r, _ -> r.link.lose() } }

    @Test fun connectionLostPool() = runTest { measure(MemoryKind.Pool, "connection lost") { r, _ -> r.link.lose() } }

    @Test fun cancelledPlain() = runTest { measure(MemoryKind.Plain, "cancelled", window = 4) { _, x -> cancelled(x) } }

    @Test fun cancelledPool() = runTest { measure(MemoryKind.Pool, "cancelled", window = 4) { _, x -> cancelled(x) } }

    private var stagedNow = true

    private suspend fun TestScope.cancelled(exchange: com.ditchoom.http.h2.client.Http2Exchange) {
        if (!stagedNow) return
        val writing = async(start = CoroutineStart.UNDISPATCHED) { exchange.body.write { writeText("y".repeat(100)) } }
        runCurrent()
        writing.cancel()
        runCurrent()
    }
}

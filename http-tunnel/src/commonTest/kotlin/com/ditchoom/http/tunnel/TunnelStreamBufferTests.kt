@file:OptIn(com.ditchoom.io.InternalIoApi::class)

package com.ditchoom.http.tunnel

import com.ditchoom.buffer.writeText
import com.ditchoom.http.Authority
import com.ditchoom.http.ExperimentalHttpApi
import com.ditchoom.http.ProtocolName
import com.ditchoom.http.RequestTarget
import com.ditchoom.http.tunnel.testkit.Http1Peer
import com.ditchoom.http.tunnel.testkit.Http2Peer
import com.ditchoom.http.tunnel.testkit.ScriptedLink
import com.ditchoom.http.tunnel.testkit.ScriptedTransport
import com.ditchoom.http.tunnel.testkit.TunnelPeer
import com.ditchoom.io.ExperimentalIoApi
import com.ditchoom.io.read
import com.ditchoom.io.write
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * What one tunnel stream holds of its memory once it ended, by how it ended, on a plain factory and on a real pool: one builder write
 * takes a run from the stream's staging, the stream ends one way, and the memory under it says what is still out (a run of the
 * same stream without the write is the control, so the connection's own buffers do not count).
 */
@ExperimentalHttpApi
@ExperimentalIoApi
class TunnelStreamBufferTests {
    private enum class Protocol { H1, H2 }

    private enum class Ending { Closed, Aborted, ResetByPeer, ConnectionLost }

    private suspend fun run(
        protocol: Protocol,
        kind: MemoryKind,
        ending: Ending,
        staged: Boolean,
        atMostAfterStream: Long = Long.MAX_VALUE,
        atMostAfterConnection: Long = Long.MAX_VALUE,
    ): Pair<Long, Long> {
        val memory = MemoryUnderTest(kind)
        val link = ScriptedLink()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val transport = ScriptedTransport(link, memory.given)
        val opener: TunnelOpener
        val peer: TunnelPeer
        when (protocol) {
            Protocol.H1 -> {
                opener = Http1Tunnels(transport, scope)
                peer = Http1Peer(link, scope)
            }
            Protocol.H2 -> {
                opener = Http2Tunnels(transport, scope)
                peer = Http2Peer(link, scope)
            }
        }
        val request = TunnelRequest.Upgrade(Authority("example.com"), RequestTarget("/chat"), ProtocolName.WebSocket)
        val opening = scope.async { opener.open(request) }
        val server = peer.accept()
        val stream = (opening.await() as? TunnelOpen.Opened)?.stream ?: fail("not opened")
        if (staged) stream.write { writeText("one") }.fold({ }, { fail("write: $it") })
        when (ending) {
            Ending.Closed -> {
                stream.close()
                server.closeWrite()
            }
            Ending.Aborted -> stream.abort()
            Ending.ResetByPeer -> {
                peer.reset()
                stream.read { readString() } // returns once the stream's reads ended
                stream.abort() // the app's own end of a stream whose peer reset it: its reads ended, it lets go
            }
            Ending.ConnectionLost -> {
                peer.lose()
                stream.read { readString() }
                stream.abort()
            }
        }
        // The stream's end, told: its reads have ended (they return, whichever way it ended).
        stream.read { readString() }
        val afterStream = memory.awaitHeld(atMostAfterStream)
        scope.coroutineContext[kotlinx.coroutines.Job]!!.cancelAndJoin()
        return afterStream to memory.awaitHeld(atMostAfterConnection)
    }

    private suspend fun measure(
        protocol: Protocol,
        kind: MemoryKind,
        ending: Ending,
    ) {
        val control = run(protocol, kind, ending, false)
        val withWrite = run(protocol, kind, ending, true, atMostAfterStream = control.first, atMostAfterConnection = control.second)
        assertTrue(withWrite.first - control.first <= 0L, "$protocol $kind $ending: what the write left out after the stream ended")
        assertTrue(withWrite.second - control.second <= 0L, "$protocol $kind $ending: what the write left out after the connection ended")
    }

    @Test fun h1ClosedPlain() = inTest { measure(Protocol.H1, MemoryKind.Plain, Ending.Closed) }

    @Test fun h1ClosedPool() = inTest { measure(Protocol.H1, MemoryKind.Pool, Ending.Closed) }

    @Test fun h1AbortedPlain() = inTest { measure(Protocol.H1, MemoryKind.Plain, Ending.Aborted) }

    @Test fun h1AbortedPool() = inTest { measure(Protocol.H1, MemoryKind.Pool, Ending.Aborted) }

    @Test fun h1ResetPlain() = inTest { measure(Protocol.H1, MemoryKind.Plain, Ending.ResetByPeer) }

    @Test fun h1ResetPool() = inTest { measure(Protocol.H1, MemoryKind.Pool, Ending.ResetByPeer) }

    @Test fun h1LostPlain() = inTest { measure(Protocol.H1, MemoryKind.Plain, Ending.ConnectionLost) }

    @Test fun h1LostPool() = inTest { measure(Protocol.H1, MemoryKind.Pool, Ending.ConnectionLost) }

    @Test fun h2ClosedPlain() = inTest { measure(Protocol.H2, MemoryKind.Plain, Ending.Closed) }

    @Test fun h2ClosedPool() = inTest { measure(Protocol.H2, MemoryKind.Pool, Ending.Closed) }

    @Test fun h2AbortedPlain() = inTest { measure(Protocol.H2, MemoryKind.Plain, Ending.Aborted) }

    @Test fun h2AbortedPool() = inTest { measure(Protocol.H2, MemoryKind.Pool, Ending.Aborted) }

    @Test fun h2ResetPlain() = inTest { measure(Protocol.H2, MemoryKind.Plain, Ending.ResetByPeer) }

    @Test fun h2ResetPool() = inTest { measure(Protocol.H2, MemoryKind.Pool, Ending.ResetByPeer) }

    @Test fun h2LostPlain() = inTest { measure(Protocol.H2, MemoryKind.Plain, Ending.ConnectionLost) }

    @Test fun h2LostPool() = inTest { measure(Protocol.H2, MemoryKind.Pool, Ending.ConnectionLost) }
}

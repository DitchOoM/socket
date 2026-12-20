@file:OptIn(com.ditchoom.io.InternalIoApi::class)

package com.ditchoom.http.tunnel

import com.ditchoom.buffer.writeText
import com.ditchoom.http.tunnel.testkit.Http2Peer
import com.ditchoom.http.tunnel.testkit.Http2TunnelRigs
import com.ditchoom.http.tunnel.testkit.PeerWindow
import com.ditchoom.http.tunnel.testkit.TunnelRig
import com.ditchoom.io.BidiStream
import com.ditchoom.io.read
import com.ditchoom.io.write
import com.ditchoom.outcome.End
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * A tunnel's writer is held by the peer's HTTP/2 windows (RFC 9113 sections 5.2 and 6.9): a write returns when the connection let go
 * of its bytes, which it does only as the stream's and the connection's send windows take them, so nothing is buffered past what the
 * peer allows and a WINDOW_UPDATE is what lets the writer go on.
 */
class Http2FlowControlTests {
    private suspend fun CoroutineScope.open(
        rigs: Http2TunnelRigs,
    ): Triple<TunnelRig, TunnelStream, BidiStream> {
        val rig = rigs.create()
        val opening = async { rig.opener.open(rig.request) }
        val server = rig.peer.accept()
        val stream = assertIs<TunnelOpen.Opened>(opening.await()).stream
        return Triple(rig, stream, server)
    }

    private suspend fun BidiStream.readExactly(count: Int): Int {
        var got = 0
        while (got < count) {
            val n = read(atLeast = 1) { readString().length }.fold({ it }, { -1 })
            if (n <= 0) break
            got += n
        }
        return got
    }

    @Test
    fun aPeerWithATinyStreamWindowAndNoWindowUpdateHoldsTheWriter() =
        inTest {
            val rigs = Http2TunnelRigs(window = PeerWindow.Initial(10))
            val (rig, stream, server) = open(rigs)
            val writing = async { stream.write { writeText("x".repeat(100)) } }
            // The window let ten bytes through; the other ninety wait for a WINDOW_UPDATE the peer never sent.
            assertEquals(10, server.readExactly(10))
            assertFalse(writing.isCompleted, "the write returned with 90 bytes past the peer's window: they were buffered")
            (rig.peer as Http2Peer).grant(100)
            assertTrue(writing.await().fold({ true }, { false }), "the write failed after the window opened")
            assertEquals(90, server.readExactly(90))
            rigs.dispose()
        }

    @Test
    fun aWindowUpdateOfTheStreamAloneDoesNotLetThroughMoreThanTheConnectionAllows() =
        inTest {
            // The stream's window is a million octets; the connection's is the protocol's 65,535.
            val rigs = Http2TunnelRigs(window = PeerWindow.Initial(1_000_000))
            val (rig, stream, server) = open(rigs)
            val writing = async { stream.write { writeText("y".repeat(70_000)) } }
            assertEquals(65_535, server.readExactly(65_535))
            assertFalse(writing.isCompleted, "the write returned with bytes past the connection's window")
            (rig.peer as Http2Peer).grant(70_000)
            assertTrue(writing.await().fold({ true }, { false }), "the write failed after the window opened")
            assertEquals(70_000 - 65_535, server.readExactly(70_000 - 65_535))
            rigs.dispose()
        }

    @Test
    fun aWriteThatIsCutByTheServersResetFailsInsteadOfWaiting() =
        inTest {
            val rigs = Http2TunnelRigs(window = PeerWindow.Initial(10))
            val (rig, stream, server) = open(rigs)
            val writing = async { stream.write { writeText("z".repeat(100)) } }
            assertEquals(10, server.readExactly(10))
            rig.peer.reset()
            val failure = writing.await().fold({ null }, { it })
            assertTrue(failure is End.PeerReset || failure is End, "the write ended with $failure")
            rigs.dispose()
        }
}


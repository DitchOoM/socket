@file:OptIn(
    com.ditchoom.io.ExperimentalIoApi::class,
    com.ditchoom.io.InternalIoApi::class,
    EngineApi::class,
    com.ditchoom.sansio.ExperimentalSansIoApi::class,
    com.ditchoom.http.ExperimentalHttpApi::class,
    ExperimentalCoroutinesApi::class,
)

package com.ditchoom.http.tunnel

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.http.tunnel.testkit.ClientReset
import com.ditchoom.http.tunnel.testkit.Http2Peer
import com.ditchoom.http.tunnel.testkit.Http2TunnelRigs
import com.ditchoom.http.tunnel.testkit.PeerWindow
import com.ditchoom.http.tunnel.testkit.RigScope
import com.ditchoom.io.Deadline
import com.ditchoom.io.MonotonicClock
import com.ditchoom.io.pipe.StreamEnder
import com.ditchoom.io.pipe.TunnelPipe
import com.ditchoom.io.queue
import com.ditchoom.outcome.End
import com.ditchoom.sansio.EngineApi
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * A graceful close waits until the messages written before it have left. A caller cancelled in that wait has said no finish, and holds the
 * stream no more: the tunnel ends at once, as an abort, so the connection, its reads and the stream's place do not stay.
 */
class TunnelCloseLeftTests {
    /** [stream]'s peer takes nothing more: messages wait to leave, a close waits for them, and the closer is cancelled. */
    private fun TestScope.leavesAClose(stream: TunnelStream) {
        val writing =
            backgroundScope.launch(
                start = CoroutineStart.UNDISPATCHED,
            ) { repeat(5) { stream.queue("four", FourLetters).let { } } }
        runCurrent()
        val closing = backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) { stream.close() }
        runCurrent()
        assertFalse(closing.isCompleted, "the close waits for the messages")
        closing.cancel()
        runCurrent()
        assertTrue(closing.isCompleted, "the close gave way")
        assertTrue(writing.isCompleted, "every write of a stream that ended has its answer")
    }

    /** What a carrier was told of its tunnel's end; it ends the pipe as HTTP/1.1's session does. */
    private class Told(
        private val pipe: TunnelPipe,
    ) : StreamEnder {
        val said = ArrayList<String>()

        override fun closed() {
            said += "closed"
        }

        override fun aborted() {
            said += "aborted"
            pipe.readsEnded(End.WeReset(com.ditchoom.outcome.EndCode.None))
        }

        override fun letGo(lent: ReadBuffer) = Unit
    }

    @Test
    fun aTunnelThatIsItsWholeConnection() =
        runTest {
            val memory = CountedMemory()
            // No lane takes from the pipe: the link's peer reads nothing.
            val pipe = TunnelPipe(memory, MonotonicClock, Int.MAX_VALUE)
            val told = Told(pipe)
            leavesAClose(PipeStream(pipe, told, backgroundScope, Deadline.UntilClosed))
            assertEquals(listOf("aborted"), told.said)
            assertEquals(0, memory.outstanding)
        }

    @Test
    fun anHttp2Tunnel() =
        runTest {
            val rig = Http2TunnelRigs(window = PeerWindow.Initial(10), where = RigScope.In(backgroundScope)).create()
            val opening = async { rig.opener.open(rig.request) }
            rig.peer.accept().let { }
            leavesAClose(assertIs<TunnelOpen.Opened>(opening.await()).stream)
            val seen = assertIs<ClientReset.Seen>((rig.peer as Http2Peer).clientReset(), "the stream keeps its place on the connection")
            assertEquals(8L, seen.code, "RST_STREAM(CANCEL)")
        }
}

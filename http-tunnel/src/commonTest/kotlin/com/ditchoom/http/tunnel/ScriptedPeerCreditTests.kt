@file:OptIn(
    com.ditchoom.io.InternalIoApi::class,
    com.ditchoom.sansio.EngineApi::class,
    kotlinx.coroutines.ExperimentalCoroutinesApi::class,
)

package com.ditchoom.http.tunnel

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.KiB
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.managed
import com.ditchoom.http.Authority
import com.ditchoom.http.ProtocolName
import com.ditchoom.http.RequestTarget
import com.ditchoom.http.tunnel.testkit.Http2Peer
import com.ditchoom.http.tunnel.testkit.ScriptedLink
import com.ditchoom.http.tunnel.testkit.ScriptedTransport
import com.ditchoom.io.ByteLink
import com.ditchoom.io.LinkReads
import com.ditchoom.io.LinkWrites
import com.ditchoom.io.Portion
import com.ditchoom.io.ReadRoom
import com.ditchoom.io.drive
import com.ditchoom.io.testkit.contract.MessageShape
import com.ditchoom.io.testkit.contract.writeMessage
import com.ditchoom.outcome.Failure
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.Driven
import com.ditchoom.sansio.Limits
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.Transport
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * The scripted peer the contract suite runs on gives credit back by half windows, as servers do. One that gives back each frame alone
 * returns every cut of a window's end for good: under a writer that is ahead of it, each round of the window adds a frame of one byte
 * and its credit, and a message of 1 MiB in small buffers went out in 31,000 frames. Counted with no clock running, not timed.
 */
class ScriptedPeerCreditTests {
    /** [link], counting the bytes that went each way. */
    private class Counted(
        private val link: ByteLink,
    ) : ByteLink by link {
        var written = 0L
        var read = 0L

        override suspend fun write(
            portion: Portion,
            to: LinkWrites,
        ) {
            written += portion.size
            link.write(portion, to)
        }

        // The pump's read: left to [link], it would go past the count.
        override suspend fun read(
            room: ReadRoom,
            to: LinkReads,
        ) = read(room.take(), to)

        override suspend fun read(
            into: WriteBuffer,
            to: LinkReads,
        ) = link.read(
            into,
            object : LinkReads by to {
                override fun bytes(count: Int) {
                    read += count
                    to.bytes(count)
                }
            },
        )
    }

    /** No bound ever passes. */
    private object Stopped : Clock {
        override fun now(): Nanos = Nanos(0L)

        override suspend fun sleepUntil(time: Nanos) = awaitCancellation()
    }

    @Test
    fun aLongMessageInManyBuffersIsAFrameEachAndCreditForHalfAWindowAtATime() =
        runTest {
            val link = ScriptedLink()
            val counted = Counted(link)
            val transport =
                object : Transport by ScriptedTransport(link, clock = Stopped) {
                    override suspend fun run(session: Driven): Failure =
                        drive(counted, session, Stopped, Limits.Default, 16.KiB, BufferFactory.managed())
                }
            val peer = Http2Peer(link, backgroundScope)
            val opening = async { Http2Tunnels(transport, backgroundScope).open(REQUEST) }
            peer.accept()
            val stream = assertIs<TunnelOpen.Opened>(opening.await()).stream
            runCurrent()

            val writtenBefore = counted.written
            val readBefore = counted.read
            assertTrue(stream.writeMessage('a', MESSAGE, MessageShape.ManyBuffers).fold({ true }, { false }), "the message did not go")
            runCurrent()

            val halfWindows = MESSAGE.inWholeBytes / HALF_WINDOW
            // Each time a WINDOW_UPDATE for the stream and one for the connection, and nothing else comes back.
            assertEquals(halfWindows * 2 * WINDOW_UPDATE, counted.read - readBefore, "bytes of credit")
            // All that is not the message is frame headers; a window ends inside a buffer at most once for each credit.
            val frames = (counted.written - writtenBefore - MESSAGE.inWholeBytes) / FRAME_HEADER
            assertTrue(frames in BUFFERS..BUFFERS + 2 * halfWindows, "$frames frames for $BUFFERS buffers")
            stream.abort()
        }

    private companion object {
        val MESSAGE = 512.KiB
        val REQUEST = TunnelRequest.Upgrade(Authority("example.com"), RequestTarget("/chat"), ProtocolName.WebSocket)

        /** How many [MessageShape.ManyBuffers] makes. */
        const val BUFFERS = 2048L
        const val FRAME_HEADER = 9
        const val WINDOW_UPDATE = FRAME_HEADER + 4
        const val HALF_WINDOW = 32_768
    }
}

package com.ditchoom.tcp.internal.seat

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.io.chunk.NotNow
import com.ditchoom.transport.IoFault
import com.ditchoom.transport.PlatformCode
import com.ditchoom.transport.PlatformDetail
import com.ditchoom.transport.SocketOperation
import com.ditchoom.transport.TransportException
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * The seat reader's inline paths on a scripted channel, with no loop and no thread: what every target that runs the seat
 * (JVM, Android, Linux) must agree on.
 */
class SeatReaderSharedTest {
    /** Chunk `k` is the one byte `k + 1`; a read while none is due finds nothing; then it fails, or the stream ends. */
    private class Script(
        var chunks: Int = 0,
        var end: Int = 0,
        var failure: TransportException? = null,
    ) : ChannelRead {
        private var taken = 0

        override fun read(into: PlatformBuffer): Int {
            failure?.let { throw it }
            if (taken < chunks) {
                into.writeByte((++taken).toByte())
                return 1
            }
            return if (end != 0) -1 else 0
        }
    }

    private class Chunks : ChunkSource {
        var taken = 0
        var givenBack = 0

        override fun take(): PlatformBuffer {
            taken++
            return BufferFactory.Default.allocate(8.bytes)
        }

        override fun giveBack(buffer: PlatformBuffer) {
            givenBack++
        }
    }

    private class NoArms : ReadInterest {
        override fun armRead() = error("an inline read never waits for the loop")
    }

    private fun PlatformBuffer.firstByte(): Int = get(0).toInt()

    @Test
    fun aReadTakesTheBytesTheChannelHasInline() =
        runTest {
            val reader = SeatReader(Script(chunks = 2), Chunks(), NoArms())
            assertEquals(1, reader.read { error("eof") }.firstByte())
            assertEquals(2, reader.read { error("eof") }.firstByte())
        }

    @Test
    fun anEmptyChannelIsNotNowAndGivesTheBufferBack() {
        val chunks = Chunks()
        val reader = SeatReader(Script(), chunks, NoArms())
        assertSame(NotNow, reader.readNow { error("eof") })
        assertEquals(1, chunks.taken)
        assertEquals(1, chunks.givenBack)
    }

    @Test
    fun theEndOfTheStreamThrowsTheCallersEof() =
        runTest {
            val reader = SeatReader(Script(end = 1), Chunks(), NoArms())
            val eof = IllegalStateException("peer finished")
            val thrown = assertFailsWith<IllegalStateException> { reader.read { eof } }
            assertSame(eof, thrown)
        }

    @Test
    fun aFailedChannelFailsEveryReadWithTheSameCause() =
        runTest {
            val cause = TransportException(IoFault.Unmapped(SocketOperation.Read, PlatformCode.Errno(5), PlatformDetail.Text("reset")))
            val reader = SeatReader(Script(failure = cause), Chunks(), NoArms())
            assertSame(cause, assertFailsWith<TransportException> { reader.read { error("eof") } })
            assertSame(cause, assertFailsWith<TransportException> { reader.read { error("eof") } })
        }

    @Test
    fun bytesLeftUnreadAreTheNextReadsBeforeAnythingTheChannelHolds() =
        runTest {
            val reader = SeatReader(Script(chunks = 2), Chunks(), NoArms())
            val first = reader.read { error("eof") }
            assertEquals(1, first.firstByte())
            reader.unread(first)
            assertSame(first, reader.read { error("eof") })
            assertTrue(reader.read { error("eof") }.firstByte() == 2)
        }
}

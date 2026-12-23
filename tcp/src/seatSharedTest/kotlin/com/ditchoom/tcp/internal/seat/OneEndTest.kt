@file:OptIn(InternalIoApi::class, ExperimentalCoroutinesApi::class)

package com.ditchoom.tcp.internal.seat

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.chunk.NotNow
import com.ditchoom.io.chunk.PackingWriter
import com.ditchoom.io.chunk.PendingWrite
import com.ditchoom.transport.TransportException
import com.ditchoom.transport.TransportFailure
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * A seat tells one end, whoever learns it first ([StreamEnds]). The socket here tells its error once, as Linux does: the call that
 * meets it takes it, and a read after that finds only the end of the bytes. Each order is forced on one thread: what happens while a
 * write call is in the operating system runs inside that call.
 */
class OneEndTest {
    /** A socket with [unread] one-byte chunks before the end of its bytes. A write runs [inCall], then fails with [error] when there is one. */
    private class ToldOnce(
        var unread: Int = 0,
        var error: TransportException? = null,
        var inCall: () -> Unit = {},
    ) : ChannelRead {
        private var next = 0

        /** Nothing has arrived yet, not even the end. */
        var empty = false

        override fun read(into: PlatformBuffer): Int {
            if (empty) return 0
            if (unread == 0) return -1
            unread--
            into.writeByte((++next).toByte())
            return 1
        }

        fun write(asked: Long): Long {
            inCall()
            val told = error ?: return asked
            error = null
            throw told
        }
    }

    private class NoLoop : WriteInterest {
        override val onLoop = false

        override fun armWrite() = error("the socket takes all it is given")

        override fun handOff() = error("one gather")

        override fun closeLink() = error("nobody cancels here")
    }

    private class Write : PendingWrite() {
        override val buffer =
            BufferFactory.managed().allocate(4.bytes).also {
                it.writeInt(7)
                it.resetForRead()
            }
        var told: Throwable? = null

        override fun written() = Unit

        override fun failed(cause: Throwable) {
            told = cause
        }
    }

    private class Rig(
        val socket: ToldOnce,
    ) {
        val arms = CountingArms()
        val steps = SteppedDispatcher()
        private val ends = StreamEnds { known -> reader.ended(known) }
        val reader: SeatReader = SeatReader(socket, CountingChunks(), arms, ends = ends)
        private val gathers =
            SeatGathers(
                { sources, count -> socket.write((0 until count).sumOf { sources[it]!!.remaining().toLong() }) },
                NoLoop(),
                coalescing = WriteCoalescing.Turn,
                ends = ends,
            )
        private val writer = PackingWriter(gathers) { _, _ -> error("no suspended callers") }.also { gathers.writer = it }
        private val scope = CoroutineScope(steps)

        fun write(): Throwable? = Write().also { it.arm() }.also { writer.submit(it) }.told

        fun readAsync() = scope.async { reader.read { EndOfStream() }[0].toInt() }

        /** A read that need not wait: its byte, or what it ended with. */
        fun readNow(): Any = reader.readNow { EndOfStream() }.let { if (it is PlatformBuffer) it[0].toInt() else it }
    }

    private val reset = TransportException(TransportFailure.Closed.ConnectionReset())
    private val brokenPipe = TransportException(TransportFailure.Closed.BrokenPipe())

    @Test
    fun aWriteThatMetTheResetTellsItToEveryReadAfterTheBytesThatCameBefore() {
        val rig = Rig(ToldOnce(unread = 2, error = reset))
        assertSame(reset, rig.write())
        assertEquals(listOf<Any>(1, 2, reset, reset), List(4) { rig.readNow() })
    }

    @Test
    fun aBrokenPipeLeavesThePeersEndTheEnd() {
        val rig = Rig(ToldOnce(unread = 1, error = brokenPipe))
        assertSame(brokenPipe, rig.write())
        assertEquals(1, rig.readNow())
        repeat(2) { assertIs<EndOfStream>(rig.readNow()) }
    }

    @Test
    fun anEndAReadSawStaysWhenAWriteFailsLater() {
        val rig = Rig(ToldOnce(error = reset))
        assertIs<EndOfStream>(rig.readNow())
        assertSame(reset, rig.write())
        assertIs<EndOfStream>(rig.readNow())
    }

    /** The write call took the socket's error and has not returned; the loop's turn reads for a waiting reader and finds the end of the bytes. */
    @Test
    fun aReadTheLoopEndsWhileTheWriteThatTookTheResetIsStillInItsCallIsTheReset() {
        val socket = ToldOnce(error = reset)
        val rig = Rig(socket)
        val read = rig.waitingRead()
        socket.inCall = {
            assertEquals(false, rig.reader.readable(), "the loop has nothing to read again: the write's return wakes the reader")
            rig.steps.runAll()
            assertTrue(!read.isCompleted, "the end was told before the write call said which it is")
        }
        assertSame(reset, rig.write())
        rig.steps.runAll()
        assertSame(reset, read.getCompletionExceptionOrNull())
    }

    /** The same moment with the peer's FIN: the write call took no error, so the end is the peer's. */
    @Test
    fun aReadTheLoopEndsWhileAWriteThatSucceedsIsInItsCallIsThePeersEnd() {
        val socket = ToldOnce()
        val rig = Rig(socket)
        val read = rig.waitingRead()
        socket.inCall = {
            assertEquals(false, rig.reader.readable())
            rig.steps.runAll()
            assertTrue(!read.isCompleted)
        }
        assertEquals(null, rig.write())
        rig.steps.runAll()
        assertIs<EndOfStream>(read.getCompletionExceptionOrNull())
    }

    /** The reader's own thread meets the end inside the call: it must wait, and the write's return wakes it with no help of the loop. */
    @Test
    fun aReadOnItsOwnThreadWaitsForTheWriteCallThatDecidesTheEnd() {
        val socket = ToldOnce(error = reset)
        val rig = Rig(socket)
        lateinit var read: Deferred<Int>
        socket.inCall = {
            assertSame(NotNow, rig.readNow())
            read = rig.readAsync()
            rig.steps.runAll()
            assertTrue(!read.isCompleted, "the end was told before the write call said which it is")
        }
        assertSame(reset, rig.write())
        rig.steps.runAll()
        assertSame(reset, read.getCompletionExceptionOrNull())
    }

    /** A read that found nothing yet and waits on the loop; then the bytes are over. */
    private fun Rig.waitingRead(): Deferred<Int> {
        socket.empty = true
        val read = readAsync()
        steps.runAll()
        assertEquals(1, arms.armCount, "the read waits on the loop")
        socket.empty = false
        return read
    }
}

package com.ditchoom.tcp.internal.seat

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.pool.RawReleaseException
import com.ditchoom.leakkit.leaked
import com.ditchoom.tcp.ReadBufferSource
import com.ditchoom.tcp.TcpConfig
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import java.lang.management.ManagementFactory
import java.net.InetSocketAddress
import java.nio.ByteBuffer
import java.nio.channels.ServerSocketChannel
import java.nio.channels.SocketChannel
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame

/**
 * [SeatReader.unread], TLS's way to leave bytes for its next read: the next read gets them before the channel's, and a
 * close given before or after it gives the buffer back exactly once. Each interleaving is forced by the order of calls.
 * The raw buffers a TLS seat takes cost nothing per read once the pool is warm (gated here under C2 and again on the
 * C1 lane), and a second give-back of one fails loudly rather than cache it twice.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SeatReaderUnreadTest {
    private val channel = ScriptedChannel()
    private val chunks = CountingChunks()
    private val arms = CountingArms()
    private val reader = SeatReader(channel, chunks, arms)
    private val steps = SteppedDispatcher()
    private val scope = CoroutineScope(steps)

    private fun read(): PlatformBuffer {
        val r = scope.async { reader.read { EndOfStream() } }
        steps.runAll()
        return r.getCompleted()
    }

    private fun frees(buffer: PlatformBuffer) = (buffer as Counted).freeCount

    @Test
    fun theNextReadGetsTheUnreadBytesBeforeTheChannels() {
        channel.send(2)
        val first = read()
        reader.unread(first)
        assertSame(first, read(), "the unread chunk comes first")
        assertEquals(1, channel.handedOut, "the channel was not read while bytes were left unread")
        assertEquals(2, read()[0].toInt(), "then the channel's next chunk")
        assertEquals(0, frees(first))
    }

    @Test
    fun aCloseAfterAnUnreadGivesTheBufferBackOnce() {
        channel.send(1)
        val first = read()
        reader.unread(first)
        reader.fail(Closed())
        reader.fail(Closed())
        assertEquals(1, frees(first))
    }

    @Test
    fun anUnreadAfterACloseGivesTheBufferBackOnce() {
        channel.send(1)
        val first = read()
        reader.fail(Closed())
        reader.unread(first)
        assertEquals(1, frees(first))
        val after = scope.async { runCatching { reader.read { EndOfStream() } } }
        steps.runAll()
        check(after.getCompleted().exceptionOrNull() is Closed) { "a read after the close fails with it" }
    }

    /** A read that waited and was delivered to, so read interest is on and the state Idle: what it got. */
    private fun readDelivered(): PlatformBuffer {
        val r = scope.async { reader.read { EndOfStream() } }
        steps.runAll()
        channel.send(1)
        assertEquals(true, reader.readable(), "a short delivery keeps read interest on")
        steps.runAll()
        return r.getCompleted()
    }

    @Test
    fun readinessWhileBytesAreUnreadDropsInterestKeepsTheBytesAndTheNextWaitArms() {
        val first = readDelivered()
        reader.unread(first)
        assertEquals(false, reader.readable(), "nobody is owed the channel's bytes: interest drops")
        assertSame(first, read(), "the unread chunk survived the drop")
        assertEquals(0, frees(first))
        val waiting = scope.async { reader.read { EndOfStream() } }
        steps.runAll()
        assertEquals(2, arms.armCount, "the wait after the drop asked for read interest again")
        waiting.cancel()
    }

    @Test
    fun anUnreadWithInterestOnLeavesItOnForTheNextWait() {
        val first = readDelivered()
        reader.unread(first)
        assertSame(first, read())
        val waiting = scope.async { reader.read { EndOfStream() } }
        steps.runAll()
        assertEquals(1, arms.armCount, "the wait after an unread cost a hop for interest that was still on")
        waiting.cancel()
    }

    /**
     * The loop saw the first chunk ahead with interest on; before it drops interest the reader takes that chunk, gives it
     * back and leaves the second unread in its place. The drop must leave the second there, not bring the first back.
     */
    @Test
    fun aDropDecidedOnTakenBytesLeavesTheOnesUnreadSince() {
        val first = readDelivered()
        reader.unread(first)
        // The loop's look: bytes ahead, interest on. The reader goes on before the loop's next step.
        assertSame(first, read())
        chunks.giveBack(first)
        channel.send(1)
        val second = read()
        reader.unread(second)
        assertEquals(true, reader.dropInterestAhead(), "the loop's step after its look")
        assertSame(second, read(), "the next read got the chunk left unread, not the one given back")
        reader.fail(Closed())
        assertEquals(1, frees(first))
        assertEquals(0, frees(second), "the reader holds it: the close gave it back too")
    }

    @Test
    fun aCancelledReadLeavesTheUnreadBytesForTheNext() {
        val first = readDelivered()
        reader.unread(first)
        val cancelled = scope.async { reader.read { EndOfStream() } }
        cancelled.cancel()
        steps.runAll()
        assertSame(first, read())
        assertEquals(0, frees(first))
    }

    @Test
    fun bytesLeftUnreadTwiceAreRefusedAndTheFirstKept() {
        channel.send(1)
        val first = read()
        reader.unread(first)
        assertFailsWith<UnreadOutOfTurn> { reader.unread(first) }
        assertSame(first, read())
        assertEquals(0, frees(first))
    }

    @Test
    fun aRawBufferGivenBackTwiceFailsLoudly() {
        val source = ReadBufferSource(TcpConfig.client(TransportConfig.Default.leaked()))
        try {
            val buffer = source.takeRaw(1024.bytes)
            source.giveBackRaw(buffer)
            assertFailsWith<RawReleaseException> { source.giveBackRaw(buffer) }
        } finally {
            // The pool keeps the buffer idle until its connection ends: this source's end gives it back to the factory.
            source.close()
        }
    }

    /**
     * TLS's raw read on a seat: a raw chunk per read, part taken and the rest unread, then given back. The pool costs that
     * path nothing: the bytes a round allocates are the reader's own suspend frames, the same as with one reused chunk and
     * no pool at all. (A handle per take, the plain read's, is printed for the record.) The channel blocks, so every
     * read is inline and only the read path is measured, not the loop's.
     */
    @Test
    fun rawReadsWithUnreadRestsCostNothingBeyondTheReadersOwnFrames() {
        val source = ReadBufferSource(TcpConfig.client(TransportConfig.Default.leaked()))
        val raw =
            object : ChunkSource {
                override fun take(): PlatformBuffer = source.takeRaw(CHUNK.bytes)

                override fun giveBack(buffer: PlatformBuffer) = source.giveBackRaw(buffer)
            }
        val one =
            object : ChunkSource {
                private val chunk = BufferFactory.Default.allocate(CHUNK.bytes)

                override fun take(): PlatformBuffer = chunk.also { it.resetForWrite() }

                override fun giveBack(buffer: PlatformBuffer) = Unit
            }
        val handles = ChunkSource { source.acquire(CHUNK.bytes) }
        val noPool = bytesPerRound(one)
        val rawPool = bytesPerRound(raw)
        val handlePool = bytesPerRound(handles)
        println("bytes per $READS reads: no pool $noPool, raw $rawPool, handles $handlePool")
        // The pool keeps its chunks idle until its connection ends: this source's end gives them back to the factory.
        source.close()
        assertEquals(noPool, rawPool, "bytes per $READS raw reads with an unread rest, against one reused chunk")
    }

    private fun bytesPerRound(chunks: ChunkSource): Long {
        val listener = ServerSocketChannel.open().bind(InetSocketAddress("127.0.0.1", 0))
        val client = SocketChannel.open(listener.localAddress)
        val peer = listener.accept()
        val seatReader = SeatReader({ client.read(it.nioBytes()) }, chunks, { error("a blocking channel never leaves the reader waiting") })
        val payload = ByteBuffer.allocateDirect(2)
        val threads = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean
        val id = Thread.currentThread().threadId()
        try {
            return runBlocking {
                suspend fun round() =
                    repeat(READS) {
                        peer.write(payload.clear())
                        // Until both bytes arrived: a read takes one byte and leaves any other unread.
                        var left = 2
                        while (left > 0) {
                            val bytes = seatReader.read { EndOfStream() }
                            bytes.position(bytes.position() + 1)
                            left--
                            if (bytes.hasRemaining()) seatReader.unread(bytes) else chunks.giveBack(bytes)
                        }
                    }
                repeat(WARM_UP) { round() }
                List(ROUNDS) {
                    val before = threads.getThreadAllocatedBytes(id)
                    round()
                    threads.getThreadAllocatedBytes(id) - before
                }.min()
            }
        } finally {
            client.close()
            peer.close()
            listener.close()
        }
    }

    private companion object {
        const val CHUNK = 64
        const val READS = 1_000
        const val WARM_UP = 30
        const val ROUNDS = 8
    }
}

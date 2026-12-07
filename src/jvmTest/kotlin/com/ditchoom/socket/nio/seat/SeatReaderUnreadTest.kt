package com.ditchoom.socket.nio.seat

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.pool.RawReleaseException
import com.ditchoom.socket.ReadBufferSource
import com.ditchoom.socket.TransportConfig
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

    private fun frees(buffer: PlatformBuffer) = (buffer as Counted).frees.get()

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

    @Test
    fun aRawBufferGivenBackTwiceFailsLoudly() {
        val source = ReadBufferSource(TransportConfig())
        val buffer = source.takeRaw(1024)
        source.giveBackRaw(buffer)
        assertFailsWith<RawReleaseException> { source.giveBackRaw(buffer) }
    }

    /**
     * TLS's raw read on a seat: a raw chunk per read, part taken and the rest unread, then given back. The pool costs that
     * path nothing: the bytes a round allocates are the reader's own suspend frames, the same as with one reused chunk and
     * no pool at all. (A handle per take, the plain read's, is printed for the record.) The channel blocks, so every
     * read is inline and only the read path is measured, not the loop's.
     */
    @Test
    fun rawReadsWithUnreadRestsCostNothingBeyondTheReadersOwnFrames() {
        val source = ReadBufferSource(TransportConfig())
        val raw =
            object : ChunkSource {
                override fun take(): PlatformBuffer = source.takeRaw(CHUNK)

                override fun giveBack(buffer: PlatformBuffer) = source.giveBackRaw(buffer)
            }
        val one =
            object : ChunkSource {
                private val chunk = BufferFactory.Default.allocate(CHUNK)

                override fun take(): PlatformBuffer = chunk.also { it.resetForWrite() }

                override fun giveBack(buffer: PlatformBuffer) = Unit
            }
        val handles = ChunkSource { source.acquire(CHUNK) }
        val noPool = bytesPerRound(one)
        val rawPool = bytesPerRound(raw)
        val handlePool = bytesPerRound(handles)
        println("bytes per $READS reads: no pool $noPool, raw $rawPool, handles $handlePool")
        assertEquals(noPool, rawPool, "bytes per $READS raw reads with an unread rest, against one reused chunk")
    }

    private fun bytesPerRound(chunks: ChunkSource): Long {
        val listener = ServerSocketChannel.open().bind(InetSocketAddress("127.0.0.1", 0))
        val client = SocketChannel.open(listener.localAddress)
        val peer = listener.accept()
        val seatReader = SeatReader({ client.read(it) }, chunks, { error("a blocking channel never leaves the reader waiting") })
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

@file:OptIn(com.ditchoom.socket.loop.InternalSocketLoopApi::class)

package com.ditchoom.socket.internal.seat

import com.ditchoom.buffer.BaseJvmBuffer
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.flow.ReadResult
import com.ditchoom.buffer.unwrapFully
import com.ditchoom.socket.SocketClosedException
import com.ditchoom.socket.TlsConfig
import com.ditchoom.socket.TransportConfig
import com.ditchoom.socket.loop.ChannelLoop
import com.ditchoom.socket.loop.LoopStopped
import com.ditchoom.socket.loop.LoopTask
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.net.InetSocketAddress
import java.nio.ByteBuffer
import java.nio.channels.ServerSocketChannel
import java.nio.channels.SocketChannel
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotSame
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * How a seat ends: whatever closes it (a cancelled write, a close from a cancelled caller, a close with TLS bytes
 * kept), a waiting reader learns it and nothing it held is left behind. Each order is forced: the reader is parked on
 * the loop before the close starts, and a 10 s bound only stops a hang from hanging the suite.
 */
class SeatCloseTests {
    private val listener = ServerSocketChannel.open().bind(InetSocketAddress("127.0.0.1", 0))
    private val client = SocketChannel.open(listener.localAddress)
    private val peer = listener.accept()

    @AfterTest
    fun closeAll() {
        client.close()
        peer.close()
        listener.close()
    }

    /** A seated socket over [client] whose reads come from [chunks]. */
    private class Probe(
        channel: SocketChannel,
        chunks: ChunkSource,
    ) : SeatClientSocket(TransportConfig.Default) {
        init {
            channel.configureBlocking(false)
            seated(TcpSeat(channel, TcpSeat.loops.next(), chunks))
        }

        val tcp: TcpSeat get() = seat
    }

    @Test
    fun aWriteCancelledWithItsBytesInFlightFailsTheWaitingReader(): Unit =
        runBlocking(Dispatchers.Default) {
            val socket = Probe(client, CountingChunks())
            val reader = async(start = CoroutineStart.UNDISPATCHED) { runCatching { socket.tcp.read(Duration.INFINITE) { EndOfStream() } } }
            // More than the send and receive buffers hold, with the peer not reading: the write parks on the loop.
            val big =
                BufferFactory.Default
                    .allocate(BIG)
                    .also { it.position(BIG) }
                    .also { it.resetForRead() }
            val writer = launch(start = CoroutineStart.UNDISPATCHED) { socket.tcp.writer.write(big) }
            // Both arm tasks ran: the key is registered with read and write interest when the cancel closes the link.
            socket.tcp.loop.barrier()
            // And the loop is busy, not in select, when the link closes: its next select drops the cancelled key, and
            // nothing about this channel is ever reported again.
            val release = socket.tcp.loop.hold()
            writer.cancel()
            release.countDown()
            val failure = withTimeout(10.seconds) { reader.await() }.exceptionOrNull()
            assertIs<SocketClosedException>(failure, "the reader still waits on a seat whose channel closed")
        }

    @Test
    fun aCloseFromACancelledCallerStillFailsTheReaderAndClosesTheChannel(): Unit =
        runBlocking(Dispatchers.Default) {
            val socket = Probe(client, CountingChunks())
            val reader = async(start = CoroutineStart.UNDISPATCHED) { runCatching { socket.tcp.read(Duration.INFINITE) { EndOfStream() } } }
            // A close in a finally block of a coroutine that was cancelled.
            launch(start = CoroutineStart.UNDISPATCHED) {
                cancel()
                socket.close()
            }.join()
            val failure = withTimeout(10.seconds) { reader.await() }.exceptionOrNull()
            assertIs<SocketClosedException>(failure, "the reader still waits on a closed socket")
            peer.socket().soTimeout = 10_000
            assertEquals(-1, peer.socket().getInputStream().read(), "the channel was left open")
        }

    @Test
    fun aCloseFreesTheBytesTlsKeptForItsNextRawRead(): Unit =
        runBlocking(Dispatchers.Default) {
            val chunks = CountingChunks()
            val socket = Probe(client, chunks)
            peer.write(ByteBuffer.wrap(byteArrayOf(1, 2, 3, 4, 5)))
            val into = BufferFactory.Default.allocate(2).unwrapFully() as BaseJvmBuffer
            var taken = 0
            while (taken == 0) taken = socket.read(into, Duration.INFINITE)
            socket.close()
            val kept = chunks.given.filter { it.filled }.single()
            assertEquals(1, kept.frees.get(), "the bytes TLS kept outlived the socket")
        }

    /**
     * An accepted connection speaks no TLS even when its config names some, so its reads reach the caller, who frees them
     * into the pool: they carry the pool's handle. A raw one's free would free the pool's storage.
     */
    @Test
    fun anAcceptedConnectionsReadsCarryAPoolHandleWhateverItsTlsConfig(): Unit =
        runBlocking(Dispatchers.Default) {
            val socket = SeatServerToClientSocket(client, TransportConfig.Default.withTls(TlsConfig.Insecure))
            peer.write(ByteBuffer.wrap(byteArrayOf(1)))
            val read = assertIs<ReadResult.Data>(socket.read(Duration.INFINITE)).buffer as PlatformBuffer
            assertNotSame(read, read.unwrapFully(), "a read handed its caller a raw pool buffer")
            read.freeNativeMemory()
            socket.close()
        }

    /** Holds the loop in a task until the returned latch opens; returns once the loop is held. */
    private fun ChannelLoop.hold(): CountDownLatch {
        val held = CountDownLatch(1)
        val release = CountDownLatch(1)
        submit(
            object : LoopTask() {
                override fun run(loop: ChannelLoop) {
                    held.countDown()
                    release.await(10, TimeUnit.SECONDS)
                }

                override fun gone(end: LoopStopped) = held.countDown()
            },
        )
        held.await(10, TimeUnit.SECONDS)
        return release
    }

    /** Returns once every task submitted to this loop before it has run. */
    private suspend fun ChannelLoop.barrier() {
        val ran = CompletableDeferred<Unit>()
        submit(
            object : LoopTask() {
                override fun run(loop: ChannelLoop) {
                    ran.complete(Unit)
                }

                override fun gone(end: LoopStopped) {
                    ran.completeExceptionally(end.cause)
                }
            },
        )
        ran.await()
    }

    private companion object {
        const val BIG = 64 * 1024 * 1024
    }
}

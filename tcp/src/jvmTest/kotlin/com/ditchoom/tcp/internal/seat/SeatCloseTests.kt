@file:OptIn(com.ditchoom.io.InternalIoApi::class)

package com.ditchoom.tcp.internal.seat

import com.ditchoom.buffer.BaseJvmBuffer
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.unwrapFully
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.loop.ChannelLoop
import com.ditchoom.io.loop.LoopStopped
import com.ditchoom.io.loop.LoopTask
import com.ditchoom.leakkit.leaked
import com.ditchoom.tcp.TcpConfig
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.TransportException
import com.ditchoom.transport.TransportFailure
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.net.InetSocketAddress
import java.net.SocketException
import java.nio.ByteBuffer
import java.nio.channels.ServerSocketChannel
import java.nio.channels.SocketChannel
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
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
    ) : SeatTcpConnection(TcpConfig.client(TransportConfig.Default.leaked())) {
        init {
            channel.configureBlocking(false)
            seated(TcpSeat(channel, TcpSeat.loops.next { throw it }, chunks = chunks))
        }

        val tcp: TcpSeat get() = seat
    }

    @Test
    fun aWriteCancelledWithItsBytesInFlightEndsNoLinkAndItsCallerLeaves(): Unit =
        runBlocking(Dispatchers.Default) {
            val socket = Probe(client, CountingChunks())
            val reader = async(start = CoroutineStart.UNDISPATCHED) { runCatching { socket.tcp.read(Duration.INFINITE) { EndOfStream() } } }
            // More than the send and receive buffers hold, with the peer not reading: the write parks on the loop.
            val big =
                BufferFactory.Default
                    .allocate(BIG.bytes)
                    .also { it.position(BIG) }
                    .also { it.resetForRead() }
            val writer = launch(start = CoroutineStart.UNDISPATCHED) { socket.tcp.writer.write(big) }
            // Both arm tasks ran: the key is registered with read and write interest when the cancel settles the write.
            socket.tcp.loop.barrier()
            // The loop is busy, not in select, when the caller gives up: it settles the write when it runs again.
            val release = socket.tcp.loop.hold()
            writer.cancel()
            release.countDown()
            // Its caller leaves (the unsent rest goes from a copy, or the write was taken back) and the link is as it was.
            withTimeout(10.seconds) { writer.join() }
            socket.tcp.loop.barrier()
            assertTrue(reader.isActive, "a cancelled write ended the link under the waiting reader")
            socket.close()
            val failure = withTimeout(10.seconds) { reader.await() }.exceptionOrNull()
            assertIs<TransportFailure.Closed>(
                assertIs<TransportException>(failure).failure,
                "the reader still waits on a seat whose channel closed",
            )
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
            assertIs<TransportFailure.Closed>(assertIs<TransportException>(failure).failure, "the reader still waits on a closed socket")
            peer.socket().soTimeout = 10_000
            assertEquals(-1, peer.socket().getInputStream().read(), "the channel was left open")
        }

    @Test
    fun aCloseFreesTheBytesTlsKeptForItsNextRawRead(): Unit =
        runBlocking(Dispatchers.Default) {
            val chunks = CountingChunks()
            val socket = Probe(client, chunks)
            peer.write(ByteBuffer.wrap(byteArrayOf(1, 2, 3, 4, 5)))
            val into = BufferFactory.Default.allocate(2.bytes).unwrapFully() as BaseJvmBuffer
            var taken = 0
            while (taken == 0) taken = socket.read(into, Duration.INFINITE)
            socket.close()
            val kept = chunks.given.filter { it.filled }.single()
            assertEquals(1, kept.freeCount, "the bytes TLS kept outlived the socket")
        }

    /**
     * A writer gave up with a part of its message out, which queues the reset, and the app closes before the loop comes to it. The peer
     * reads a reset: an end would tell it that the part is all.
     */
    @Test
    fun aCloseThatPassesTheResetOfACutMessageSendsNoEnd(): Unit =
        runBlocking(Dispatchers.Default) {
            val socket = Probe(client, CountingChunks())
            val release = socket.tcp.loop.hold()
            socket.tcp.abort()
            socket.close()
            release.countDown()
            peer.socket().soTimeout = 10_000
            val told = runCatching { peer.socket().getInputStream().read() }
            assertIs<SocketException>(told.exceptionOrNull(), "the peer of a cut message read an end: $told")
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
        withTimeout(10.seconds) { ran.await() }
    }

    private companion object {
        const val BIG = 64 * 1024 * 1024
    }
}

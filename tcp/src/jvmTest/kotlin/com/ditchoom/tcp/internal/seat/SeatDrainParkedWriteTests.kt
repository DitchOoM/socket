@file:OptIn(com.ditchoom.io.InternalIoApi::class)

package com.ditchoom.tcp.internal.seat

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.bytes
import com.ditchoom.io.loop.ChannelLoop
import com.ditchoom.io.loop.LoopStopped
import com.ditchoom.io.loop.LoopTask
import com.ditchoom.transport.TransportException
import com.ditchoom.transport.TransportFailure
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.net.InetSocketAddress
import java.nio.channels.ServerSocketChannel
import java.nio.channels.SocketChannel
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.seconds

/**
 * A close that starts the seat's drain while a caller is inside a gather write: the drain's abandon of the waiting gather runs
 * before the caller parks, so what the caller parks afterwards must still fail, and not wait for write readiness the drain never
 * asks for (a write that never ends cannot be left even by a cancelled caller: it waits for its gather uncancellably). The order is
 * forced: the caller is held inside its system call until the loop has run the drain. The 10 s bound only stops a hang from
 * hanging the suite.
 */
class SeatDrainParkedWriteTests {
    private val listener = ServerSocketChannel.open().bind(InetSocketAddress("127.0.0.1", 0))
    private val client = SocketChannel.open(listener.localAddress)
    private val peer = listener.accept()

    @AfterTest
    fun closeAll() {
        client.close()
        peer.close()
        listener.close()
    }

    /**
     * A channel whose writes, once the kernel took their bytes, say so ([began]) and wait for [proceed] before they return: the caller is
     * inside its gather, with its count in hand and nothing parked yet, while the test moves the loop.
     */
    private class HeldWrites(
        private val inner: NioSeatChannel,
    ) : SeatChannel by inner {
        val began = CountDownLatch(1)
        val proceed = CountDownLatch(1)

        override fun write(
            sources: Array<com.ditchoom.buffer.ReadBuffer?>,
            count: Int,
        ): Long {
            val written = inner.write(sources, count)
            began.countDown()
            check(proceed.await(10, TimeUnit.SECONDS)) { "the test never let the write go on" }
            return written
        }
    }

    @Test
    fun aWriteThatParksAfterTheDrainBeganFailsAndDoesNotWaitForTheDrainsEnd(): Unit =
        runBlocking(Dispatchers.Default) {
            client.configureBlocking(false)
            val held = HeldWrites(NioSeatChannel(client))
            val seat = TcpSeat(held, TcpSeat.loops.next(), CountingChunks())
            // More than the send and receive buffers hold, with the peer not reading: the write is partial and parks.
            val big =
                BufferFactory.Default
                    .allocate(BIG.bytes)
                    .also { it.position(BIG) }
                    .also { it.resetForRead() }
            // Not a child of this test: a write that never ends is also one a cancelled caller cannot leave, and the test must still end.
            val writing = CoroutineScope(Dispatchers.Default).async { runCatching { seat.writer.write(big) } }
            check(held.began.await(10, TimeUnit.SECONDS)) { "the write never reached the channel" }
            // The drain runs on the loop now: nothing is parked yet, so its abandon finds no gather to fail.
            check(seat.finish { }) { "the seat was closed already" }
            seat.loop.barrier()
            held.proceed.countDown()
            val failure = withTimeout(10.seconds) { writing.await() }.exceptionOrNull()
            assertIs<TransportFailure.Closed>(
                assertIs<TransportException>(failure).failure,
                "a write parked after the drain began is still waiting: $failure",
            )
        }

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

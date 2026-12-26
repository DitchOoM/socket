@file:OptIn(com.ditchoom.io.InternalIoApi::class)

package com.ditchoom.tcp.internal.seat

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.bytes
import com.ditchoom.io.loop.ChannelLoop
import com.ditchoom.io.loop.LoopStopped
import com.ditchoom.io.loop.LoopTask
import com.ditchoom.transport.ClosedFault
import com.ditchoom.transport.TransportException
import com.ditchoom.transport.TransportFailure
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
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
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * A close that starts the seat's drain while a caller is inside a gather write that takes a part of its message: the rest parks after the
 * drain began, and goes on as the peer reads, the FIN behind all of it; at the drain's end the connection is reset and the writer fails (a
 * write that never ends cannot be left even by a cancelled caller: it waits for its gather uncancellably). The order is forced: the caller is
 * held inside its system call until the loop has run the drain. The 10 s bound only stops a hang from hanging the suite.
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

    /** What ending our direction finds: the connection there, or reset by the peer before. */
    private enum class EndFinds { TheConnection, Nothing }

    /**
     * A channel whose writes, once the kernel took their bytes, say so ([began]) and wait for [proceed] before they return: the caller is
     * inside its gather, with its count in hand and nothing parked yet, while the test moves the loop.
     */
    private class HeldWrites(
        private val inner: NioSeatChannel,
        private val finds: EndFinds,
    ) : SeatChannel by inner {
        val began = CountDownLatch(1)
        val proceed = CountDownLatch(1)

        /** How the seat ended our direction, in order. */
        val ends = java.util.concurrent.CopyOnWriteArrayList<String>()

        override fun endOutput() {
            ends += "fin"
            if (finds == EndFinds.Nothing) throw TransportException(ClosedFault.Closed)
            inner.endOutput()
        }

        override fun closeNow() {
            ends += "closed"
            inner.closeNow()
        }

        override fun abortNow() {
            ends += "reset"
            inner.abortNow()
        }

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

    /** How much the peer reads to the clean end. */
    private fun peerReadsAll(): Long =
        run {
            val into = java.nio.ByteBuffer.allocateDirect(1 shl 20)
            var all = 0L
            while (true) {
                into.clear()
                val n = peer.read(into)
                if (n < 0) break
                all += n
            }
            all
        }

    @Test
    fun aWriteThatParksAfterTheDrainBeganGoesToItsEndBeforeTheFin(): Unit =
        runBlocking(Dispatchers.Default) {
            val (seat, held, writing) = writeUnderADrain()
            assertEquals(BIG.toLong(), peerReadsAll(), "a part of the message, and then a clean end")
            assertTrue(withTimeout(10.seconds) { writing.await() }.isSuccess, "the writer hears that its message went")
            assertEquals(listOf("fin"), held.ends)
            seat.endDrain()
        }

    @Test
    fun aWriteStillWaitingAtTheDrainsEndFailsAndTheConnectionIsReset(): Unit =
        runBlocking(Dispatchers.Default) {
            val (seat, held, writing) = writeUnderADrain()
            seat.endDrain()
            val failure = withTimeout(10.seconds) { writing.await() }.exceptionOrNull()
            assertIs<TransportFailure.Closed>(
                assertIs<TransportException>(failure).failure,
                "a write parked after the drain began is still waiting: $failure",
            )
            // Asked of the seat's side: macOS may drop a reset sent right behind data, and the peer would wait for ever.
            seat.loop.barrier()
            assertEquals(listOf("reset"), held.ends, "a clean end after a part of the message")
        }

    /** The loop ends under a close whose message has a part out: a reset, as at the drain's end. */
    @Test
    fun aLoopThatStopsWithAPartOutResetsTheConnection(): Unit =
        runBlocking(Dispatchers.Default) {
            val (seat, held, writing) = writeUnderADrain()
            seat.loop.barrier { seat.loopStopped(LoopStopped(IllegalStateException("stopped by the test"))) }
            assertTrue(withTimeout(10.seconds) { writing.await() }.isFailure)
            assertEquals(listOf("reset"), held.ends, "a clean end after a part of the message")
        }

    /** The reset is queued when the seat ends for another reason: what ends it first resets, or an end would go ahead of the reset. */
    @Test
    fun aSeatThatFailsBeforeItsResetRunsEndsWithTheReset(): Unit =
        runBlocking(Dispatchers.Default) {
            client.configureBlocking(false)
            val held = HeldWrites(NioSeatChannel(client), EndFinds.TheConnection)
            val seat = TcpSeat(held, TcpSeat.loops.next { throw it }, CountingChunks())
            seat.loop.barrier {
                seat.abort()
                seat.loopStopped(LoopStopped(IllegalStateException("stopped by the test")))
            }
            seat.loop.barrier()
            assertEquals(listOf("reset"), held.ends.distinct())
        }

    /** The peer reset the connection before our FIN: the seat ends as a failed one, its close is over, and the loop serves on. */
    @Test
    fun anEndThatFindsTheConnectionGoneEndsTheSeatAndNotTheLoop(): Unit =
        runBlocking(Dispatchers.Default) {
            val over = CompletableDeferred<Unit>()
            val (seat, held, writing) = writeUnderADrain(EndFinds.Nothing) { over.complete(Unit) }
            assertEquals(BIG.toLong(), peerReadsAll())
            writing.await()
            withTimeout(10.seconds) { over.await() }
            seat.loop.barrier()
            assertEquals(listOf("fin", "closed"), held.ends)
        }

    /** A seat whose graceful close began while its caller's write was inside the channel, and that write, which has a part out and parks. */
    private suspend fun writeUnderADrain(
        finds: EndFinds = EndFinds.TheConnection,
        ended: Runnable = Runnable { },
    ): Triple<TcpSeat, HeldWrites, Deferred<Result<Int>>> {
        client.configureBlocking(false)
        val held = HeldWrites(NioSeatChannel(client), finds)
        val seat = TcpSeat(held, TcpSeat.loops.next { throw it }, CountingChunks())
        // More than the send and receive buffers hold, with the peer not reading: the write is partial and parks.
        val big =
            BufferFactory.Default
                .allocate(BIG.bytes)
                .also { it.position(BIG) }
                .also { it.resetForRead() }
        // Not a child of this test: a write that never ends is also one a cancelled caller cannot leave, and the test must still end.
        val writing = CoroutineScope(Dispatchers.Default).async { runCatching { seat.writer.write(big) } }
        check(held.began.await(10, TimeUnit.SECONDS)) { "the write never reached the channel" }
        // The drain runs on the loop now: nothing is parked yet.
        check(seat.finish(ended)) { "the seat was closed already" }
        seat.loop.barrier()
        held.proceed.countDown()
        return Triple(seat, held, writing)
    }

    /** [block] ran on the loop, and everything queued before it. */
    private suspend fun ChannelLoop.barrier(block: () -> Unit = { }) {
        val ran = CompletableDeferred<Unit>()
        submit(
            object : LoopTask() {
                override fun run(loop: ChannelLoop) {
                    block()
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

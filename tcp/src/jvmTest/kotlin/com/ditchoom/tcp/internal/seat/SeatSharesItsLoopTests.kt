@file:OptIn(
    com.ditchoom.io.InternalIoApi::class,
    com.ditchoom.transport.InternalSocketApi::class,
    com.ditchoom.sansio.ExperimentalSansIoApi::class,
)

package com.ditchoom.tcp.internal.seat

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.codec.EncodeContext
import com.ditchoom.buffer.managed
import com.ditchoom.io.HeldOver
import com.ditchoom.io.loop.ChannelLoop
import com.ditchoom.io.loop.ChannelSeat
import com.ditchoom.io.loop.LoopStopped
import com.ditchoom.io.loop.LoopTask
import com.ditchoom.io.loop.Ops
import com.ditchoom.io.loop.SocketRef
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.Nanos
import com.ditchoom.tcp.FrameFeed
import com.ditchoom.tcp.TestFeedPort
import com.ditchoom.tcp.Tick
import com.ditchoom.tcp.TickCodec
import com.ditchoom.testkit.FakeTcpConnection
import com.ditchoom.transport.TransportException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.async
import kotlinx.coroutines.completeWith
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.net.InetSocketAddress
import java.nio.ByteBuffer
import java.nio.channels.Pipe
import java.nio.channels.ServerSocketChannel
import java.nio.channels.SocketChannel
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.coroutines.CoroutineContext
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** What a connection's own code on the loop may not do: hold back the wakes of the others, or leave its own read waiting for ever. */
class SeatSharesItsLoopTests {
    private val listener = ServerSocketChannel.open().bind(InetSocketAddress("127.0.0.1", 0))
    private val open = ArrayList<AutoCloseable>().apply { add(listener) }
    private val loop = ChannelLoop("shared-by-two").also { it.start() }

    @AfterTest
    fun closeAll() = open.asReversed().forEach { it.close() }

    /** A connection whose bytes the test hands over itself, so that they are there when the loop's turn asks for them. */
    private class HandedOver(
        inner: SeatChannel,
    ) : SeatChannel by inner {
        val arrived = ArrayDeque<ByteArray>()

        override fun read(into: PlatformBuffer): Int {
            val bytes = arrived.removeFirstOrNull() ?: return 0
            for (byte in bytes) into.writeByte(byte)
            return bytes.size
        }
    }

    /** A seat of [loop] on a loopback connection. */
    private fun seat(chunks: ChunkSource): Pair<TcpSeat, HandedOver> {
        val ours = SocketChannel.open(listener.localAddress).also { open += it }
        open += listener.accept()
        ours.configureBlocking(false)
        val channel = HandedOver(NioSeatChannel(ours))
        return TcpSeat(channel, loop, chunks) to channel
    }

    private object Room : ChunkSource {
        override fun take(): PlatformBuffer = BufferFactory.managed().allocate(256.bytes)
    }

    private object StoodStill : Clock {
        override fun now(): Nanos = Nanos(0L)

        override suspend fun sleepUntil(time: Nanos) = Unit
    }

    private fun frame(): ByteArray {
        val bytes = BufferFactory.managed().allocate(TickCodec.HEADER.bytes)
        TickCodec().encode(bytes, Tick().also { it.id = 1 }, EncodeContext.Empty)
        bytes.resetForRead()
        return ByteArray(TickCodec.HEADER) { bytes.readByte() }
    }

    /**
     * One turn of the loop reads for a waiting reader and then runs another connection's receiver. The receiver's code may take long, and it
     * may wait for what that reader does: the reader is woken before it runs. The order of the two in the turn is the test's.
     */
    @Test
    fun aReaderIsWokenBeforeAnotherConnectionsReceiverRuns(): Unit =
        runBlocking(Dispatchers.Default) {
            val order = CopyOnWriteArrayList<String>()
            val (reads, itsBytes) = seat(Room)
            val (receives, theOthers) = seat(Room)
            val logged =
                object : CoroutineDispatcher() {
                    override fun dispatch(
                        context: CoroutineContext,
                        block: Runnable,
                    ) {
                        order += "reader woken"
                    }
                }
            CoroutineScope(logged).launch(start = CoroutineStart.UNDISPATCHED) { reads.read(Duration.INFINITE) { EndOfStream() } }
            val codec = TickCodec()
            val feed =
                FrameFeed(
                    decoder = codec,
                    framing = codec,
                    maxFrameBytes = 1024.bytes,
                    handler = { _, _ -> order += "receiver ran" },
                    link = FakeTcpConnection().connection,
                    memory = BufferFactory.managed(),
                    clock = StoodStill,
                    replyCap = 1024.bytes,
                    heldBoundNanos = Long.MAX_VALUE,
                    watch = { _, _ -> },
                    sent = { },
                    received = { },
                    failed = { },
                ).also { it.attach(TestFeedPort(onLoop = { loop.onLoop })) }
            assertEquals(PushInstall.Installed, receives.push(feed, HeldOver.Nothing) { })
            loop.barrier()
            order.clear()
            loop.barrier { inOneTurn(reads, itsBytes, receives, theOthers) }
            loop.barrier()
            assertEquals(listOf("reader woken", "receiver ran"), order.toList())
        }

    /** The loop's turn at a channel of its own, in which it is at [first] and then at [second], each with bytes to read. */
    private fun inOneTurn(
        first: TcpSeat,
        firstBytes: HandedOver,
        second: TcpSeat,
        secondBytes: HandedOver,
    ) {
        val pipe = Pipe.open()
        pipe.source().configureBlocking(false)
        open += AutoCloseable { pipe.source().close() }
        open += AutoCloseable { pipe.sink().close() }
        pipe.sink().write(ByteBuffer.allocate(1))
        loop.attach(
            SocketRef(pipe.source()),
            Ops.READ,
            object : ChannelSeat {
                override fun ready(ops: Int) {
                    pipe.source().read(ByteBuffer.allocate(1))
                    firstBytes.arrived += byteArrayOf(1)
                    secondBytes.arrived += frame()
                    first.ready(Ops.READ)
                    second.ready(Ops.READ)
                }

                override fun loopStopped(end: LoopStopped) = Unit
            },
        )
    }

    /** Runs [block] on the loop, and returns once it ran. */
    private suspend fun ChannelLoop.barrier(block: () -> Unit = { }) {
        val ran = CompletableDeferred<Unit>()
        submit(
            object : LoopTask() {
                override fun run(loop: ChannelLoop) {
                    ran.completeWith(runCatching(block))
                }

                override fun gone(end: LoopStopped) {
                    ran.completeExceptionally(end.cause)
                }
            },
        )
        withTimeout(10.seconds) { ran.await() }
    }

    /** The application's buffer factory refuses just as a read's deadline fires: the read ends, which has no other deadline, and the loop serves on. */
    @Test
    fun aDeadlineThatFindsNoRoomToLookStillEndsTheRead(): Unit =
        runBlocking(Dispatchers.Default) {
            var asked = 0
            val (seat, _) =
                seat {
                    // The first is the read's own look; the second is the deadline's.
                    if (++asked > 1) throw IllegalStateException("no room")
                    Room.take()
                }
            val read = async { runCatching { seat.read(1.milliseconds) { EndOfStream() } } }
            val failure = withTimeout(10.seconds) { read.await() }.exceptionOrNull()
            assertIs<TransportException>(failure)
            // The loop serves on: a stopped one fails this with why.
            loop.barrier()
        }
}

@file:OptIn(com.ditchoom.transport.InternalSocketApi::class, com.ditchoom.sansio.ExperimentalSansIoApi::class)

package com.ditchoom.tcp.internal.seat

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.KiB
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.codec.Codec
import com.ditchoom.buffer.codec.DecodeContext
import com.ditchoom.buffer.codec.EncodeContext
import com.ditchoom.buffer.codec.FrameDetector
import com.ditchoom.buffer.codec.FrameSize
import com.ditchoom.buffer.codec.WireSize
import com.ditchoom.buffer.stream.StreamProcessor
import com.ditchoom.io.queue
import com.ditchoom.io.read
import com.ditchoom.io.write
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Observer
import com.ditchoom.sansio.Watch
import com.ditchoom.tcp.Tcp
import com.ditchoom.tcp.TcpConfig
import com.ditchoom.tcp.TcpConnection
import com.ditchoom.tcp.TcpReads
import com.ditchoom.tcp.asTestConnection
import com.ditchoom.testshared.AllocationWindows
import com.ditchoom.transport.IoTuning
import com.ditchoom.transport.LinkNames
import com.ditchoom.transport.ObserverDrains
import com.ditchoom.transport.TextCodec
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.runBlocking
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.StandardSocketOptions
import java.nio.ByteBuffer
import java.nio.channels.ServerSocketChannel
import java.nio.channels.SocketChannel
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Bytes a scoped read of bytes that are there, and a send the kernel takes at once, allocate on the calling thread, on a
 * real loopback connection on the owned loop: none. `jvmAllocationC1Test` runs this with C2 off as well, and
 * [ObservedScopedIoAllocationTest] with an observer on the link.
 */
open class ScopedIoAllocationTest {
    /** The bytes a round still has to read: a field, since a captured local would be a 16 B reference cell per round. */
    private var left = 0

    /** Whether the link counts its bytes for an observer, as a connect with one does. */
    protected open val observed: Boolean = false

    /** The link's own end: what the peer sends is not "there" until the kernel has queued it here. */
    private lateinit var received: SocketChannel

    private fun withLink(
        adaptive: Boolean = false,
        factory: BufferFactory = OwnFactory,
        readRoom: ByteCount = MESSAGE.bytes,
        test: suspend (TcpConnection, SocketChannel) -> Unit,
    ) = runBlocking {
        ServerSocketChannel.open().use { server ->
            server.bind(InetSocketAddress(InetAddress.getByName(LOOPBACK), 0))
            // The receive window is set before the connect, where it is the TCP window: BIG unread bytes must queue on the
            // link's end, and a host's default (Windows loopback: 64 KiB) holds fewer, which no pause would change.
            val channel = SocketChannel.open()
            channel.setOption(StandardSocketOptions.SO_RCVBUF, RECEIVE_WINDOW)
            channel.connect(server.localAddress)
            received = channel
            // Not the default factory itself, whose shared pool's buffers would take a whole round in one read.
            val config =
                TransportConfig.Default
                    .withBufferFactory(
                        factory,
                    ).withIo(IoTuning.Default.withReadBufferSize(readRoom))
            val link = SeatAcceptedTcpConnection(channel, TcpConfig.client(config), adaptiveReads = adaptive)
            if (observed) (link.scopedReads as TcpReads).observe(ObservedLinks.watch, LinkNames.next("tcp"), Tcp)
            try {
                server.accept().use { peer -> test(link.asTestConnection(), peer) }
            } finally {
                link.close()
            }
        }
    }

    private object OwnFactory : BufferFactory by BufferFactory.Default

    /** The least a round of [OPS] allocates, after warming up; [between] prepares each round, unmeasured. */
    private inline fun leastPerRound(
        between: () -> Unit,
        round: () -> Unit,
    ): List<Long> {
        repeat(WARM_UP) {
            between()
            round()
        }
        val id = Thread.currentThread().id
        return AllocationWindows.roundsOn(longArrayOf(id), ROUNDS, beforeEach = { between() }) { round() }.all(0)
    }

    private fun nothing(
        what: String,
        rounds: List<Long>,
    ) = assertEquals(0L, rounds.min(), "bytes per round of $OPS ${what}s: $rounds")

    @Test
    fun aReadOfBytesThatAreThereAllocatesNothing() =
        withLink { link, peer ->
            val fill = ByteBuffer.allocateDirect(OPS * MESSAGE)
            val rounds =
                leastPerRound({ peer.fill(fill) }) {
                    repeat(OPS) {
                        link
                            .read {
                                check(remaining == MESSAGE)
                                skip()
                            }.fold({ }, { error("$it") })
                    }
                }
            nothing("read", rounds)
        }

    /**
     * `stats()` of a link nobody watches is the one shared answer: nothing is allocated asking, and nothing is counted. On a watched
     * link the reads counted are the reads made, so the counters the gates above run beside do their work and stay at 0 B.
     */
    @Test
    fun statsOfAnUnwatchedLinkAllocatesNothing_andOfAWatchedOneCountsTheReadsMade() =
        withLink { link, peer ->
            val fill = ByteBuffer.allocateDirect(OPS * MESSAGE)
            if (observed) {
                peer.fill(fill)
                repeat(OPS) { link.read { skip() }.fold({ }, { error("$it") }) }
                val counted = link.stats() as com.ditchoom.tcp.LinkStats.Counted
                assertEquals(OPS.toLong(), counted.reads)
                assertEquals((OPS * MESSAGE).toLong(), counted.bytesIn.inWholeBytes)
            } else {
                val rounds = leastPerRound({ }) { repeat(OPS) { check(link.stats() === com.ditchoom.tcp.LinkStats.NotCounted) } }
                nothing("stats", rounds)
            }
        }

    /**
     * The same gate with the room adapting: reads that fill the room double it, so a read takes more than one message.
     * Counted in bytes, not reads; the least of the rounds is still nothing (the room's sizes are pooled after warm-up).
     */
    @Test
    fun aReadWhoseRoomGrowsAllocatesNothing() =
        withLink(adaptive = true) { link, peer ->
            val fill = ByteBuffer.allocateDirect(OPS * MESSAGE)
            val rounds =
                leastPerRound({ peer.fill(fill) }) {
                    left = OPS * MESSAGE
                    while (left > 0) {
                        link
                            .read {
                                left -= remaining
                                skip()
                            }.fold({ }, { error("$it") })
                    }
                }
            nothing("read", rounds)
        }

    /**
     * The default factory is `BufferPool.io`, whose 128 KiB class answers the room an adaptive read grows to: a read of a
     * 100 000 B message that fills the 64 KiB room doubles it, the next such message is one read of more than a run, and a
     * read that size allocates nothing (a pool of runs only, which held the room at a run, cost a second read each time).
     */
    @Test
    fun aReadWhoseRoomGrewPastARunTakesTheWholeMessageFromTheDefaultPoolAllocatingNothing() =
        withLink(adaptive = true, factory = TransportConfig.Default.bufferFactory, readRoom = 64.KiB) { link, peer ->
            val fill = ByteBuffer.allocateDirect(BIG)
            var largest = 0
            val rounds =
                leastPerRound({ peer.fill(fill) }) {
                    left = BIG
                    while (left > 0) {
                        link
                            .read {
                                left -= remaining
                                if (remaining > largest) largest = remaining
                                skip()
                            }.fold({ }, { error("$it") })
                    }
                }
            assertTrue(largest > 64.KiB.inWholeBytes, "the room never grew past one run: the largest read was $largest B")
            nothing("read", rounds)
        }

    @Test
    fun aReadOfWhatTheLastOneLeftThatAreThereAllocatesNothing() =
        withLink { link, peer ->
            val fill = ByteBuffer.allocateDirect(OPS * MESSAGE)
            val rounds =
                leastPerRound({ peer.fill(fill) }) {
                    repeat(OPS * 2) { link.read { skip(MESSAGE / 2) }.fold({ }, { error("$it") }) }
                }
            nothing("read of part", rounds)
        }

    @Test
    fun aSendTheKernelTakesAllocatesNothing() =
        withLink { link, peer ->
            val bytes = BufferFactory.Default.allocate(MESSAGE.bytes)
            peer.drainInBackground()
            repeat(MESSAGE) { bytes.writeByte(1) }
            val rounds =
                leastPerRound({ }) {
                    repeat(OPS) {
                        bytes.resetForRead()
                        link.write(bytes).fold({ }, { error("$it") })
                    }
                }
            nothing("send", rounds)
        }

    @Test
    fun aMessageSentAndOneReceivedAllocateAtMostTheirFrame() =
        withLink { link, peer ->
            val fill = ByteBuffer.allocateDirect(OPS * MESSAGE)
            peer.drainInBackground()
            repeat(OPS) {
                fill.put(0)
                fill.put((MESSAGE - 2).toByte())
                fill.position(fill.position() + MESSAGE - 2)
            }
            val queued =
                leastPerRound({ }) { repeat(OPS) { link.queue(MESSAGE, Padding).fold({ }, { error("$it") }) } }
            val sent =
                leastPerRound({ }) { repeat(OPS) { link.write(MESSAGE, Padding).fold({ }, { error("$it") }) } }
            val received =
                leastPerRound({ peer.fill(fill) }) {
                    repeat(OPS) { link.read(Padding) { n: Int -> check(n == MESSAGE) }.fold({ }, { error("$it") }) }
                }
            assertTrue(queued.min() / OPS <= SEND_FRAME, "bytes per round of $OPS queued messages: $queued")
            assertTrue(sent.min() / OPS <= SEND_FRAME, "bytes per round of $OPS sent messages: $sent")
            assertTrue(received.min() / OPS <= RECEIVE_FRAME, "bytes per round of $OPS received messages: $received")
        }

    /**
     * Writes [from] to the link and returns once all of it is queued on the link's end, so each read of the round finds
     * its [MESSAGE] bytes there. Waiting by a fixed pause is a guess: where the loopback is a virtual NIC (WSL2's
     * mirrored 127.0.0.1, 1500-byte frames), a loaded host delivers the bytes later than any pause, and a read that
     * finds half a message fails the round for a reason that is not the library's.
     */
    private fun SocketChannel.fill(from: ByteBuffer) {
        from.clear()
        val total = from.remaining()
        while (from.hasRemaining()) write(from)
        val queued = received.socket().getInputStream()
        // A hang guard, not a measurement: the waiter ends when the bytes are there, and a join that times out only reports the hang.
        val waiter =
            Thread {
                while (queued.available() < total) Thread.sleep(SETTLE_MILLIS)
            }.also {
                it.isDaemon = true
                it.start()
            }
        waiter.join(ARRIVAL_WAIT_MILLIS)
        if (waiter.isAlive) {
            waiter.interrupt()
            error("only ${queued.available()} of $total bytes reached the link's end in $ARRIVAL_WAIT_MILLIS ms")
        }
    }

    /**
     * Reads off what the link sends, on a thread of its own until the peer closes, so a send never waits on the unsent limit for a
     * peer that reads only between rounds (a limit that holds a stalled peer's queue to 64 KiB is the point of it, and this test's
     * peer must not look stalled to it). Only the sender's thread is measured.
     */
    private fun SocketChannel.drainInBackground() {
        val peer = this
        thread(name = "peer-drain", isDaemon = true) {
            val sink = ByteBuffer.allocateDirect(1 shl 16)
            try {
                while (peer.read(sink.clear()) >= 0) Unit
            } catch (_: java.io.IOException) {
                // closed by the test
            }
        }
    }

    /** A frame of [MESSAGE] bytes, its length in the first two; the value is its size. */
    private object Padding : Codec<Int>, FrameDetector {
        override val wireSize: WireSize = WireSize.atLeast(ByteCount.ZERO)

        override fun encode(
            buffer: WriteBuffer,
            value: Int,
            context: EncodeContext,
        ) {
            buffer.writeShort((value - 2).toShort())
            repeat(value - 2) { buffer.writeByte(0) }
        }

        override fun wireSize(
            value: Int,
            context: EncodeContext,
        ): WireSize = WireSize.exact(value.bytes)

        override fun frameSize(
            stream: StreamProcessor,
            baseOffset: Int,
        ): FrameSize = TextCodec.frameSize(stream, baseOffset)

        override fun decode(
            buffer: ReadBuffer,
            context: DecodeContext,
        ): Int = buffer.readShort() + 2
    }

    private companion object {
        const val LOOPBACK = "127.0.0.1"
        const val MESSAGE = 64
        const val OPS = 500
        const val BIG = 100_000
        const val WARM_UP = 200
        const val ROUNDS = 8
        const val RECEIVE_WINDOW = 1024 * 1024
        const val SETTLE_MILLIS = 1L
        const val ARRIVAL_WAIT_MILLIS = 10_000L

        /** A message's own bytes: measured 16 to send, and to receive the guarded view its decoder reads, 24 (C2) or 56 (C1). */
        const val SEND_FRAME = 16L
        const val RECEIVE_FRAME = 56L
    }
}

/** [ScopedIoAllocationTest] on an observed link: counting its bytes allocates nothing either. */
class ObservedScopedIoAllocationTest : ScopedIoAllocationTest() {
    override val observed: Boolean = true
}

@OptIn(ExperimentalSansIoApi::class)
private object ObservedLinks {
    /** An observer that keeps nothing: only the library's cost is counted. */
    val watch = Watch.of(Observer { }, ObserverDrains)
}

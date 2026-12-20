@file:OptIn(com.ditchoom.transport.InternalSocketApi::class, com.ditchoom.sansio.ExperimentalSansIoApi::class, com.ditchoom.sansio.RecordsRealBytes::class)

package com.ditchoom.tcp.internal.seat

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.MiB
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.bytes
import com.ditchoom.io.read
import com.ditchoom.io.write
import com.ditchoom.sansio.FromStart
import com.ditchoom.sansio.Recorder
import com.ditchoom.sansio.Replaying
import com.ditchoom.sansio.WhenFull
import com.ditchoom.sansio.Where
import com.ditchoom.tcp.TcpConfig
import com.ditchoom.tcp.TcpConnection
import com.ditchoom.tcp.TcpReads
import com.ditchoom.transport.IoTuning
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.runBlocking
import java.lang.management.ManagementFactory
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
 * What a TCP connection allocates on the calling thread when a recording is attached to it, beside what it allocates when none is
 * (0 B, gated by [ScopedIoAllocationTest]): a connection that nobody records and one whose recording is attached but could keep no
 * more (its budget spent) both cost nothing per read and per send; one that keeps real bytes pays for its copy, a bounded few
 * hundred bytes a read, which the test prints (`-i`) so a change shows in review.
 */
class RecordedIoAllocationTest {
    /** The link's own end: what the peer sends is not "there" until the kernel has queued it here. */
    private lateinit var received: SocketChannel

    private val threads = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean

    private fun withLink(
        recorder: Recorder<FromStart>?,
        test: suspend (TcpConnection, SocketChannel) -> Unit,
    ) = runBlocking {
        ServerSocketChannel.open().use { server ->
            server.bind(InetSocketAddress(InetAddress.getByName(LOOPBACK), 0))
            val channel = SocketChannel.open()
            channel.setOption(StandardSocketOptions.SO_RCVBUF, 1024 * 1024)
            channel.connect(server.localAddress)
            received = channel
            val config =
                TransportConfig.Default
                    .withBufferFactory(OwnFactory)
                    .withIo(IoTuning.Default.withReadBufferSize(MESSAGE.bytes))
            val link = SeatAcceptedTcpConnection(channel, TcpConfig.client(config), adaptiveReads = false)
            if (recorder != null) {
                val on = Replaying.of(recorder, com.ditchoom.io.MonotonicClock, BufferFactory.Default) as Replaying.On
                (link.scopedReads as TcpReads).recordTo(on.lane(Where.Session("tcp-1"), "tcp"))
            }
            try {
                server.accept().use { peer -> test(link, peer) }
            } finally {
                link.close()
            }
        }
    }

    private object OwnFactory : BufferFactory by BufferFactory.Default

    private inline fun leastPerRound(
        between: () -> Unit,
        round: () -> Unit,
    ): List<Long> {
        repeat(WARM_UP) {
            between()
            round()
        }
        val id = Thread.currentThread().threadId()
        return List(ROUNDS) {
            between()
            val before = threads.getThreadAllocatedBytes(id)
            round()
            threads.getThreadAllocatedBytes(id) - before
        }
    }

    private suspend fun readRounds(
        link: TcpConnection,
        peer: SocketChannel,
    ): List<Long> {
        val fill = ByteBuffer.allocateDirect(OPS * MESSAGE)
        return leastPerRound({ peer.fill(fill) }) {
            repeat(OPS) { link.read { skip() }.fold({ }, { error("$it") }) }
        }
    }

    private suspend fun sendRounds(link: TcpConnection): List<Long> {
        val bytes = BufferFactory.Default.allocate(MESSAGE.bytes)
        repeat(MESSAGE) { bytes.writeByte(1) }
        return leastPerRound({ }) {
            repeat(OPS) {
                bytes.resetForRead()
                link.write(bytes).fold({ }, { error("$it") })
            }
        }
    }

    @Test
    fun aConnectionWhoseRecordingKeepsNothingMoreAllocatesNothingPerReadAndPerSend() {
        // A budget of two facts: spent by the first reads, after which every read and send is refused by one look.
        val spent = Recorder<FromStart>(1.bytes, WhenFull.Stop)
        withLink(spent) { link, peer ->
            peer.drainInBackground()
            val reads = readRounds(link, peer)
            val sends = sendRounds(link)
            println("recording spent: ${reads.min()} B per $OPS reads, ${sends.min()} B per $OPS sends")
            assertEquals(0L, reads.min(), "bytes per round of $OPS reads with a spent recording: $reads")
            assertEquals(0L, sends.min(), "bytes per round of $OPS sends with a spent recording: $sends")
        }
        spent.release()
    }

    @Test
    fun aConnectionThatKeepsItsBytesPaysForTheCopyOnlyAndSaysWhatItPays() {
        val recorder = Recorder<FromStart>(512.MiB, WhenFull.Stop)
        withLink(recorder) { link, peer ->
            peer.drainInBackground()
            val reads = readRounds(link, peer)
            val sends = sendRounds(link)
            println("PROBE used=${recorder.used.inWholeBytes} B, facts=${recorder.recording().all.size}")
            val perRead = reads.min() / OPS
            val perSend = sends.min() / OPS
            println("recording on: $perRead B per read of $MESSAGE B, $perSend B per send of $MESSAGE B")
            assertTrue(perRead in 1..READ_BOUND, "bytes per recorded read: $perRead")
            assertTrue(perSend in 1..SEND_BOUND, "bytes per recorded send: $perSend")
        }
        recorder.release()
    }

    @Test
    fun probeLane() {
        val recorder = Recorder<FromStart>(512.MiB, WhenFull.Stop)
        val on = Replaying.of(recorder, com.ditchoom.io.MonotonicClock, BufferFactory.managed()) as Replaying.On
        val lane = on.lane(Where.Session("tcp-1"), "tcp")
        val buf = BufferFactory.managed().allocate(64.bytes)
        repeat(64) { buf.writeByte(1) }
        val id = Thread.currentThread().threadId()
        fun probe(name: String, op: () -> Unit) {
            repeat(2000) { op() }
            val before = threads.getThreadAllocatedBytes(id)
            repeat(500) { op() }
            println("PROBE $name: ${(threads.getThreadAllocatedBytes(id) - before) / 500} B")
        }
        probe("tell0") { lane.tell("fin") }
        probe("tell1") { lane.tell("write", 5L) }
        val direct = BufferFactory.Default.allocate(64.bytes)
        repeat(64) { direct.writeByte(1) }
        probe("tellDirect") { direct.position(0); direct.setLimit(64); lane.tell("read", direct, 64L) }
        probe("tellBytes") { buf.position(0); buf.setLimit(64); lane.tell("read", buf, 64L) }
    }

    private fun SocketChannel.fill(from: ByteBuffer) {
        from.clear()
        val total = from.remaining()
        while (from.hasRemaining()) write(from)
        val queued = received.socket().getInputStream()
        val giveUp = System.nanoTime() + ARRIVAL_NANOS
        while (queued.available() < total) {
            check(System.nanoTime() < giveUp) { "only ${queued.available()} of $total bytes reached the link's end" }
            Thread.sleep(1)
        }
    }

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

    private companion object {
        const val LOOPBACK = "127.0.0.1"
        const val MESSAGE = 64
        const val OPS = 500
        const val WARM_UP = 200
        const val ROUNDS = 8
        const val ARRIVAL_NANOS = 10_000_000_000L
        const val READ_BOUND = 1_000L
        const val SEND_BOUND = 600L
    }
}

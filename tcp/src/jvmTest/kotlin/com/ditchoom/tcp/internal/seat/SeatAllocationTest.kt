@file:OptIn(com.ditchoom.io.InternalIoApi::class)

package com.ditchoom.tcp.internal.seat

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.unwrapFully
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.chunk.PendingWrite
import com.ditchoom.io.loop.ChannelLoop
import com.ditchoom.testkit.evidence.PerfEvidence
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import java.lang.management.ManagementFactory
import java.net.InetSocketAddress
import java.nio.ByteBuffer
import java.nio.channels.Pipe
import java.nio.channels.SelectionKey
import java.nio.channels.Selector
import java.nio.channels.ServerSocketChannel
import java.nio.channels.SocketChannel
import java.util.function.Consumer
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration

/**
 * The seat's steady state allocates nothing on the loop's thread (a read that waits, a write that parks) and nothing
 * on the caller's thread for writes to a link that can take them leave inline
 * (one `write` each, or packed), over a real loopback connection whose peer drains on its own thread. The C1 lane runs
 * this again with C2 off (`jvmAllocationC1Test`), so a pass that only escape analysis earns shows as bytes there.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SeatAllocationTest {
    private val threads = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean

    private class Reused(
        size: Int,
    ) : PendingWrite() {
        override val buffer: PlatformBuffer = BufferFactory.Default.allocate(size.bytes)
        var done = 0

        override fun written() {
            done++
        }

        override fun failed(cause: Throwable) = throw cause
    }

    @Test
    fun inlineWritesOnASeatAllocateNothing() {
        val listener = ServerSocketChannel.open().bind(InetSocketAddress("127.0.0.1", 0))
        val client = SocketChannel.open(listener.localAddress)
        val peer = listener.accept()
        val drain =
            thread(name = "peer-drain", isDaemon = true) {
                val sink = ByteBuffer.allocateDirect(1 shl 16)
                while (peer.read(sink.clear()) >= 0) Unit
            }
        val loop = ChannelLoop("alloc-loop").also { it.start() }
        client.configureBlocking(false)
        val seat = TcpSeat(client, loop) { error("no reads here") }
        val write = Reused(64)
        val id = Thread.currentThread().id
        val perRound =
            run {
                repeat(WARM_UP) { round(seat, write) }
                List(ROUNDS) {
                    val before = threads.getThreadAllocatedBytes(id)
                    round(seat, write)
                    threads.getThreadAllocatedBytes(id) - before
                }
            }
        seat.close()
        client.close()
        peer.close()
        listener.close()
        drain.join(10_000)
        PerfEvidence.record(
            SeatAllocationTest::class.java,
            "inlineWrites",
            "bytes per round of $WRITES_PER_ROUND inline writes",
            perRound.min(),
            "bytes",
            gate = 0L,
        )
        assertEquals(0L, perRound.min(), "bytes per round of $WRITES_PER_ROUND inline writes: $perRound")
        assertEquals((WARM_UP + ROUNDS) * WRITES_PER_ROUND, write.done)
    }

    /** The same inline writes with the unsent limit on (the kernel's own question included): still nothing on the caller's thread. */
    @Test
    fun inlineWritesOnASeatWithAnUnsentLimitAllocateNothing() {
        assumeNativesBuiltForThisHost()
        val listener = ServerSocketChannel.open().bind(InetSocketAddress("127.0.0.1", 0))
        val client = SocketChannel.open(listener.localAddress)
        val peer = listener.accept()
        val drain =
            thread(name = "peer-drain", isDaemon = true) {
                val sink = ByteBuffer.allocateDirect(1 shl 16)
                try {
                    while (peer.read(sink.clear()) >= 0) Unit
                } catch (_: java.io.IOException) {
                    // closed by the test
                }
            }
        val loop = ChannelLoop("alloc-loop-limit").also { it.start() }
        client.configureBlocking(false)
        val opened = openUnsentSocket(client)
        val ready = kotlin.test.assertIs<UnsentOpened.Ready>(opened, "the natives of this host are on the test classpath")
        val limit =
            if (ready.counted) UnsentLimit.Counted(UnsentRule(), ready.socket) else UnsentLimit.KernelKept(UnsentRule(), ready.socket)
        val seat = TcpSeat(client, loop, limit) { error("no reads here") }
        val write = Reused(64)
        val id = Thread.currentThread().id
        val perRound =
            run {
                repeat(WARM_UP) { round(seat, write) }
                List(ROUNDS) {
                    val before = threads.getThreadAllocatedBytes(id)
                    round(seat, write)
                    threads.getThreadAllocatedBytes(id) - before
                }
            }
        seat.close()
        client.close()
        peer.close()
        listener.close()
        drain.join(10_000)
        assertEquals(0L, perRound.min(), "bytes per round of $WRITES_PER_ROUND inline writes under a limit: $perRound")
    }

    /** A header and a body written as one gather on a link that is free: the caller's thread allocates nothing, as for two inline writes. */
    @Test
    fun aGroupWrittenInlineOnASeatAllocatesNothing() {
        val listener = ServerSocketChannel.open().bind(InetSocketAddress("127.0.0.1", 0))
        val client = SocketChannel.open(listener.localAddress)
        val peer = listener.accept()
        val drain =
            thread(name = "peer-drain", isDaemon = true) {
                val sink = ByteBuffer.allocateDirect(1 shl 16)
                try {
                    while (peer.read(sink.clear()) >= 0) Unit
                } catch (_: java.io.IOException) {
                    // closed by the test
                }
            }
        val loop = ChannelLoop("alloc-loop-group").also { it.start() }
        client.configureBlocking(false)
        val seat = TcpSeat(client, loop) { error("no reads here") }
        val header = BufferFactory.Default.allocate(64.bytes)
        val body = BufferFactory.Default.allocate(1024.bytes)
        val group = listOf<com.ditchoom.buffer.ReadBuffer>(header, body)
        val id = Thread.currentThread().id

        fun groupRound() {
            repeat(WRITES_PER_ROUND) {
                header.position(0)
                header.setLimit(64)
                body.position(0)
                body.setLimit(1024)
                var answer = seat.writer.writeGroupNow(group)
                // A full send buffer parks the rest on the loop; a busy link answers NotNow: wait it out, then go again.
                var spins = 0
                while (answer !== Unit) {
                    check(spins++ < 50_000_000) { "the group never went: $answer" }
                    check(answer !is Throwable) { "write failed: $answer" }
                    Thread.onSpinWait()
                    answer =
                        if (answer is com.ditchoom.io.chunk.NowWrite) {
                            answer.look()
                        } else {
                            header.position(0)
                            body.position(0)
                            seat.writer.writeGroupNow(group)
                        }
                }
            }
        }
        val perRound =
            run {
                repeat(WARM_UP) { groupRound() }
                List(ROUNDS) {
                    val before = threads.getThreadAllocatedBytes(id)
                    groupRound()
                    threads.getThreadAllocatedBytes(id) - before
                }
            }
        seat.close()
        client.close()
        peer.close()
        listener.close()
        drain.join(10_000)
        PerfEvidence.record(
            SeatAllocationTest::class.java,
            "inlineGroupWrites",
            "bytes per round of $WRITES_PER_ROUND inline two-buffer groups",
            perRound.min(),
            "bytes",
            gate = 0L,
        )
        // What the JDK's own gathering write costs on this socket for these buffers (an IOVec and its shadows): the seat adds nothing to it.
        val jdk = jdkCostOfGatheredWrites(header, body)
        assertEquals(
            jdk,
            perRound.min(),
            "bytes per round of $WRITES_PER_ROUND inline two-buffer groups: $perRound; a bare channel's gathering write: $jdk",
        )
    }

    private fun jdkCostOfGatheredWrites(
        header: PlatformBuffer,
        body: PlatformBuffer,
    ): Long {
        val listener = ServerSocketChannel.open().bind(InetSocketAddress("127.0.0.1", 0))
        val client = SocketChannel.open(listener.localAddress)
        val peer = listener.accept()
        val drain =
            thread(name = "peer-drain-jdk", isDaemon = true) {
                val sink = ByteBuffer.allocateDirect(1 shl 16)
                try {
                    while (peer.read(sink.clear()) >= 0) Unit
                } catch (_: java.io.IOException) {
                    // closed by the test
                }
            }
        val id = Thread.currentThread().id
        val h = (header.unwrapFully() as com.ditchoom.buffer.BaseJvmBuffer).byteBuffer
        val b = (body.unwrapFully() as com.ditchoom.buffer.BaseJvmBuffer).byteBuffer
        val both = arrayOf(h, b)

        fun round() {
            repeat(WRITES_PER_ROUND) {
                h.position(0).limit(64)
                b.position(0).limit(1024)
                while (b.hasRemaining() || h.hasRemaining()) client.write(both, 0, 2)
            }
        }
        try {
            repeat(WARM_UP) { round() }
            return List(ROUNDS) {
                val before = threads.getThreadAllocatedBytes(id)
                round()
                threads.getThreadAllocatedBytes(id) - before
            }.min()
        } finally {
            client.close()
            peer.close()
            listener.close()
            drain.join(10_000)
        }
    }

    /** A reused direct chunk per read: the seat's own cost, not a pool's. */
    private class OneChunk : ChunkSource {
        private val chunk = BufferFactory.Default.allocate(CHUNK.bytes)

        override fun take(): PlatformBuffer = chunk.also { it.resetForWrite() }
    }

    private fun loopThreadOf(loop: ChannelLoop): Long =
        Thread
            .getAllStackTraces()
            .keys
            .single { it.name == loop.name }
            .id

    /**
     * A read that waits for the loop costs the loop nothing beyond the JDK's selector: the select, the read into a chunk,
     * parking it read ahead and waking the reader (read interest stays on between waits) allocate, on the loop thread,
     * exactly what the same steps cost a bare [Selector] on the same socket, round after round: 0 B where its descriptor
     * is in `Integer`'s cache. The caller's side (its coroutine, its continuation, its Waiting) is reported, not gated.
     */
    @Test
    fun aReadThatWaitsForTheLoopAllocatesNothingOnTheLoop() {
        readWaitsOnTheLoop("read-alloc-loop")
    }

    /**
     * The same on a socket whose descriptor is past `Integer`'s cache (above 127), as every Windows socket handle is
     * and as a server's sockets are once it holds a hundred connections. There the JDK's selector pays 16 B a wait
     * (see [jdkCostOfReadWaits]) and the loop must pay that and nothing more.
     */
    @Test
    fun aReadThatWaitsOnAHighDescriptorCostsTheLoopOnlyTheJdkSelectorsBoxes() {
        val held = List(HIGH_DESCRIPTOR_PIPES) { Pipe.open() }
        try {
            val jdk = readWaitsOnTheLoop("read-alloc-loop-high-fd")
            val boxes = JDK_BOXES_PER_READ_WAIT * INTEGER_BYTES * WAITS_PER_ROUND
            assertEquals(boxes, jdk, "the JDK selector's own bytes per round on a descriptor past Integer's cache")
        } finally {
            held.forEach {
                it.source().close()
                it.sink().close()
            }
        }
    }

    /** Gates the loop's bytes per round of read waits at the JDK's own cost on the same socket, and returns that cost. */
    private fun readWaitsOnTheLoop(loopName: String): Long {
        val listener = ServerSocketChannel.open().bind(InetSocketAddress("127.0.0.1", 0))
        val client = SocketChannel.open(listener.localAddress)
        val peer = listener.accept()
        client.configureBlocking(false)
        val jdk = jdkCostOfReadWaits(client, peer)
        val loop = ChannelLoop(loopName).also { it.start() }
        val seat = TcpSeat(client, loop, chunks = OneChunk())
        val loopThread = loopThreadOf(loop)
        val one = ByteBuffer.allocateDirect(1)
        val loopBytes = LongArray(ROUNDS)
        val callerBytes = LongArray(ROUNDS)
        val caller = Thread.currentThread().id
        try {
            runBlocking {
                suspend fun round() {
                    repeat(WAITS_PER_ROUND) {
                        // Started undispatched: it returns here once the read found nothing and waits on the loop.
                        val read = async(start = CoroutineStart.UNDISPATCHED) { seat.read(Duration.INFINITE) { EndOfStream() } }
                        check(!read.isCompleted) { "the read did not wait" }
                        peer.write(one.clear())
                        // Not await(): its completion handler on the read's job would make the loop's resume
                        // dispose of one node among two, which kotlinx pays for with a marker object.
                        while (!read.isCompleted) yield()
                        check(read.getCompleted().remaining() == 1)
                    }
                }
                repeat(WARM_UP_WAITS) { round() }
                for (i in 0 until ROUNDS) {
                    val loopBefore = threads.getThreadAllocatedBytes(loopThread)
                    val callerBefore = threads.getThreadAllocatedBytes(caller)
                    round()
                    loopBytes[i] = threads.getThreadAllocatedBytes(loopThread) - loopBefore
                    callerBytes[i] = threads.getThreadAllocatedBytes(caller) - callerBefore
                }
            }
        } finally {
            seat.close()
            client.close()
            peer.close()
            listener.close()
        }
        println("caller bytes per read wait: ${callerBytes.min() / WAITS_PER_ROUND} (rounds: ${callerBytes.toList()})")
        // The most common round, not the least: an allocation that lands just past a round's end is charged to the
        // next round (Windows run 47743036879: [..., 24560, 24592], summing to exactly 8 × 24576), which pulls the
        // minimum 16 B under the true cost; a one-off JIT charge pulls a single round over it.
        val typical =
            loopBytes
                .toList()
                .groupingBy { it }
                .eachCount()
                .maxBy { it.value }
                .key
        assertEquals(
            jdk,
            typical,
            "loop bytes per round of $WAITS_PER_ROUND read waits: ${loopBytes.toList()}; the JDK's selector alone costs this socket $jdk",
        )
        return jdk
    }

    /**
     * What one round of read waits costs a bare [Selector] on [client], done as the seat does each (select and read, with
     * `OP_READ` left on between waits), on this thread. Every JDK selector (epoll, kqueue, wepoll; JDK 25) maps channels
     * by `Map<Integer, SelectionKeyImpl> fdToKey` and boxes the descriptor for `putIfAbsent` on each interest change and
     * for `get` on each ready event: one 16 B `Integer` a wait once the descriptor is past the cache (above 127, as every
     * Windows socket handle is), 0 B below it. An interest change, which a wait no longer makes, boxes two more: 48 B a
     * wait measured before on Windows (wepoll) and macOS (kqueue, descriptor 160+).
     */
    private fun jdkCostOfReadWaits(
        client: SocketChannel,
        peer: SocketChannel,
    ): Long {
        val selector = Selector.open()
        val key = client.register(selector, SelectionKey.OP_READ)
        val one = ByteBuffer.allocateDirect(1)
        val into = ByteBuffer.allocateDirect(CHUNK)
        val ignored = Consumer<SelectionKey> {}
        val id = Thread.currentThread().id

        fun waits(count: Int) =
            repeat(count) {
                peer.write(one.clear())
                check(selector.select(ignored) == 1)
                check(client.read(into.clear()) == 1)
            }
        try {
            return bytesPerRoundOfWaits(id, ::waits)
        } finally {
            key.cancel()
            selector.close()
        }
    }

    /**
     * What [WAITS_PER_ROUND] waits cost on this thread, by the slope between rounds of [WAITS_PER_ROUND] and of twice that:
     * what a round pays once, however many waits it holds, is in both and cancels. That is the instrument's own cost (the
     * two `ThreadMXBean` reads that bracket a round, which a small runner leaves in an interpreter or C1 frame that does not
     * elide their allocation: CI run 49319127710 read 112 B in every round of two readings) and any other fixed cost of
     * the measuring thread. The loop's rounds are read from the caller's thread and carry none of it, so one size of round
     * held the loop to a bill it was never sent.
     */
    private fun bytesPerRoundOfWaits(
        id: Long,
        waits: (Int) -> Unit,
    ): Long {
        repeat(WARM_UP_WAITS) { waits(WAITS_PER_ROUND) }
        val small = LongArray(ROUNDS)
        val large = LongArray(ROUNDS)
        for (i in 0 until ROUNDS) {
            var before = threads.getThreadAllocatedBytes(id)
            waits(WAITS_PER_ROUND)
            small[i] = threads.getThreadAllocatedBytes(id) - before
            before = threads.getThreadAllocatedBytes(id)
            waits(2 * WAITS_PER_ROUND)
            large[i] = threads.getThreadAllocatedBytes(id) - before
        }
        return large.min() - small.min()
    }

    /**
     * A write the send buffer cannot take parks on the loop, which finishes it when the socket drains and resumes the
     * writer: on the loop thread, nothing beyond what the JDK's selector pays for each `OP_WRITE` the park arms, sees
     * and drops ([jdkCostOfWriteReadies]). That is 0 B where the descriptor is in `Integer`'s cache; on Windows, whose
     * socket handles never are, it is 48 B a ready (JFR allocation stacks: every one an `Integer.valueOf` in
     * `WEPollSelectorImpl.processUpdateQueue` or `processEvents`), and how many readies a round sees is the kernel's
     * choice, so a round must cost a whole number of them.
     */
    @Test
    fun aWriteParkedOnTheLoopAllocatesNothingOnTheLoop() {
        writeParksOnTheLoop("write-alloc-loop")
    }

    /** The same on a descriptor past `Integer`'s cache, where every platform's selector pays what Windows always does. */
    @Test
    fun aWriteParkedOnAHighDescriptorCostsTheLoopOnlyTheJdkSelectorsBoxes() {
        val held = List(HIGH_DESCRIPTOR_PIPES) { Pipe.open() }
        try {
            val perReady = writeParksOnTheLoop("write-alloc-loop-high-fd")
            assertEquals(JDK_BOXES_PER_WRITE_READY * INTEGER_BYTES, perReady, "the JDK selector's own bytes per write ready")
        } finally {
            held.forEach {
                it.source().close()
                it.sink().close()
            }
        }
    }

    /** Gates the loop's bytes per round of parked writes at whole JDK readies, and returns the JDK's cost of one. */
    private fun writeParksOnTheLoop(loopName: String): Long {
        val listener = ServerSocketChannel.open().bind(InetSocketAddress("127.0.0.1", 0))
        val client = SocketChannel.open(listener.localAddress)
        val peer = listener.accept()
        val drain =
            thread(name = "peer-drain", isDaemon = true) {
                val sink = ByteBuffer.allocateDirect(1 shl 16)
                while (peer.read(sink.clear()) >= 0) Unit
            }
        val loop = ChannelLoop(loopName).also { it.start() }
        client.configureBlocking(false)
        val perReady = jdkCostOfWriteReadies(client)
        val seat = TcpSeat(client, loop) { error("no reads here") }
        val loopThread = loopThreadOf(loop)
        val big = BufferFactory.Default.allocate(BIG_WRITE.bytes)
        val loopBytes = LongArray(ROUNDS)
        try {
            runBlocking {
                suspend fun round() {
                    repeat(PARKS_PER_ROUND) {
                        big.position(0)
                        big.setLimit(BIG_WRITE)
                        check(seat.writer.write(big) == BIG_WRITE)
                    }
                }
                repeat(WARM_UP_PARKS) { round() }
                for (i in 0 until ROUNDS) {
                    val before = threads.getThreadAllocatedBytes(loopThread)
                    round()
                    loopBytes[i] = threads.getThreadAllocatedBytes(loopThread) - before
                }
            }
        } finally {
            seat.close()
            client.close()
            peer.close()
            listener.close()
            drain.join(10_000)
        }
        val beyondTheJdk = if (perReady == 0L) loopBytes.min() else loopBytes.minOf { it % perReady }
        assertEquals(
            0L,
            beyondTheJdk,
            "loop bytes per round of $PARKS_PER_ROUND parked writes: ${loopBytes.toList()}, the JDK's per ready: $perReady",
        )
        return perReady
    }

    /**
     * What one `OP_WRITE` ready costs a bare [Selector] on [client], done as a park does it (arm `OP_WRITE`, select, drop
     * it), on this thread: three boxed descriptors (see [jdkCostOfReadWaits]), 0 B below `Integer`'s cache. An empty
     * send buffer is writable, so each select returns at once.
     */
    private fun jdkCostOfWriteReadies(client: SocketChannel): Long {
        val selector = Selector.open()
        val key = client.register(selector, SelectionKey.OP_READ)
        val ignored = Consumer<SelectionKey> {}
        val id = Thread.currentThread().id

        fun readies(count: Int) =
            repeat(count) {
                key.interestOps(SelectionKey.OP_WRITE)
                check(selector.select(ignored) == 1)
                key.interestOps(0)
            }
        try {
            val round = bytesPerRoundOfWaits(id, ::readies)
            check(round % WAITS_PER_ROUND == 0L) { "the JDK's bytes per round of readies: $round" }
            return round / WAITS_PER_ROUND
        } finally {
            key.cancel()
            selector.close()
        }
    }

    private fun round(
        seat: TcpSeat,
        write: Reused,
    ) {
        repeat(WRITES_PER_ROUND) {
            val target = write.done + 1
            write.buffer.position(0)
            write.buffer.setLimit(64)
            write.arm()
            seat.writer.submit(write)
            // A full send buffer parks the rest on the loop: wait for it, so the next arm finds the write done.
            while (write.done < target) Thread.onSpinWait()
        }
    }

    private companion object {
        const val CHUNK = 64
        const val WARM_UP_WAITS = 40
        const val WAITS_PER_ROUND = 512
        const val BIG_WRITE = 8 * 1024 * 1024
        const val WARM_UP_PARKS = 20
        const val PARKS_PER_ROUND = 16
        const val WARM_UP = 200
        const val ROUNDS = 8
        const val WRITES_PER_ROUND = 1_024

        /** Two descriptors each: enough to put the next socket's past 127 on Linux and macOS. */
        const val HIGH_DESCRIPTOR_PIPES = 64
        const val JDK_BOXES_PER_READ_WAIT = 1
        const val JDK_BOXES_PER_WRITE_READY = 3

        /**
         * What the JDK selector's box of one descriptor past `Integer`'s cache costs: 16 B, or none in the allocation tasks, whose JVM
         * widens the cache (`-XX:AutoBoxCacheMax`, build.gradle.kts) so that no gate measures how many descriptors its JVM holds.
         */
        val INTEGER_BYTES: Long =
            run {
                val first: Any = java.lang.Integer.valueOf(100_000)
                val second: Any = java.lang.Integer.valueOf(100_000)
                if (first === second) 0L else 16L
            }
    }
}

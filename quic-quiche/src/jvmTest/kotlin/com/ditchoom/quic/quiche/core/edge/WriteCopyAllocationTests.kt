package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.io.testkit.bufferOrNull
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.StreamWrite
import com.ditchoom.quic.getOrElse
import com.ditchoom.quic.handleStreams
import com.ditchoom.quic.quiche.core.loop.LoopSet
import com.ditchoom.quic.quiche.core.testing.testNetStack
import com.ditchoom.quic.quiche.core.testing.withDescriptorsAbove127
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.testsuite.quic.skipOnMissingNativeLib
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Job
import kotlinx.coroutines.withTimeout
import java.lang.management.ManagementFactory
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.Continuation
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.startCoroutine
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.fail
import kotlin.time.Duration.Companion.seconds
import com.ditchoom.testshared.AllocationWindows

/**
 * What a write's copy costs, counted: 16 MiB one way in 1 KiB and 64 KiB writes through (a) the public write, which
 * copies into the stream's send queue before quiche copies it again; (b) the zero-copy write the public path had before
 * the queue (quiche reads the caller's buffer in place); (c) the bytes sent as one value, encoded in place into the
 * send queue. Every row fills its buffer from the same source first, as an application producing the bytes would.
 * Per write: the bytes the caller's thread and the loop allocate, the caller's resumes; per MiB: the CPU both threads
 * spent. Reported, not gated: the core's allocation gates pin the value send.
 */
class WriteCopyAllocationTests {
    private val loops = LoopSet(1, stack = testNetStack)

    @AfterTest
    fun closeLoops() = loops.close()

    private enum class Shape(
        val label: String,
    ) {
        Queue("(a) copy into the send queue (public write)"),
        InPlace("(b) zero-copy, quiche reads the caller's buffer (pre-#1050 write)"),
        Value("(c) one value encoded in place into the send queue"),
    }

    @Test
    fun theWriteShapesAreCounted() =
        recordedBlocking {
            withDescriptorsAbove127 {
                skipOnMissingNativeLib(WriteCopyAllocationTests::class) {
                    withCoreServer(onConnection = { drain(it) }) { server ->
                        for (size in listOf(1_024, 65_536)) {
                            for (shape in Shape.values()) row(server.port, shape, size)
                        }
                    }
                }
            }
        }

    private suspend fun drain(connection: CoreConnection) {
        connection.handleStreams { stream ->
            while (true) {
                when (val read = stream.read(10.seconds).bufferOrNull()) {
                    is ReadBuffer -> read.freeIfNeeded()
                    else -> break
                }
            }
            stream.close()
        }
    }

    /**
     * What one write cost the caller's thread and the loop, in bytes allocated: over all the measured writes, and in the
     * least of [ROUNDS] rounds of them. A write's own allocation recurs every round; work charged to a thread once, such
     * as a compile request's string resolution or the loop recording an ended connection, does not.
     */
    private class Counted(
        val caller: Double,
        val loop: Double,
        val leastCaller: Double,
        val leastLoop: Double,
        val rounds: String,
    )

    private suspend fun row(
        port: Int,
        shape: Shape,
        size: Int,
    ): Counted {
        val client = connectCore(port, loops = loops, factory = BufferPool.io)
        val dispatcher = Counting(CALLER)
        val done = CompletableFuture<kotlin.Result<Pair<String, Counted>>>()
        suspend {
            val source =
                BufferPool.io.allocate(size.bytes).apply {
                    repeat(size) { writeByte(it.toByte()) }
                    resetForRead()
                }
            val writes = TOTAL / size
            val write: suspend () -> Unit =
                when (shape) {
                    Shape.Queue -> {
                        val stream =
                            client.connection
                                .public()
                                .open()
                                .getOrElse { fail("not opened: $it") }
                        val mine = BufferPool.io.allocate(size.bytes)
                        val w: suspend () -> Unit = {
                            fill(mine, source)
                            if (stream.send.seam.write(mine) !== StreamWrite.Written) fail("not written")
                        }
                        w
                    }
                    Shape.InPlace -> {
                        val stream = client.connection.openStream()
                        val mine = BufferPool.io.allocate(size.bytes)
                        val w: suspend () -> Unit = {
                            fill(mine, source)
                            while (mine.remaining() > 0) stream.writeAvailable(mine, 10.seconds)
                        }
                        w
                    }
                    Shape.Value -> {
                        val stream =
                            client.connection
                                .public()
                                .open()
                                .getOrElse { fail("not opened: $it") }
                        val mine = BufferPool.io.allocate(size.bytes)
                        val w: suspend () -> Unit = {
                            fill(mine, source)
                            if (stream.send.seam.writeValue(mine, Remaining) !== StreamWrite.Written) fail("not sent")
                        }
                        w
                    }
                }
            repeat(WARM_WRITES) { write() }
            val mx = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean
            val me = Thread.currentThread().id
            val loop = threadId(client.loop.name)
            val callerBytes = AllocationWindows.allocatedBytes(me)
            val loopBytes = AllocationWindows.allocatedBytes(loop)
            val callerCpu = mx.getThreadCpuTime(me)
            val loopCpu = mx.getThreadCpuTime(loop)
            val resumes = dispatcher.dispatches.get()
            val perRound = writes / ROUNDS
            val callerRounds = DoubleArray(ROUNDS)
            val loopRounds = DoubleArray(ROUNDS)
            repeat(ROUNDS) { round ->
                val callerFrom = AllocationWindows.allocatedBytes(me)
                val loopFrom = AllocationWindows.allocatedBytes(loop)
                repeat(perRound) { write() }
                callerRounds[round] = (AllocationWindows.allocatedBytes(me) - callerFrom).toDouble() / perRound
                loopRounds[round] = (AllocationWindows.allocatedBytes(loop) - loopFrom).toDouble() / perRound
            }
            val n = (perRound * ROUNDS).toDouble()
            val mib = (perRound.toLong() * ROUNDS * size).toDouble() / 1_048_576
            val counted =
                Counted(
                    (AllocationWindows.allocatedBytes(me) - callerBytes) / n,
                    (AllocationWindows.allocatedBytes(loop) - loopBytes) / n,
                    callerRounds.min(),
                    loopRounds.min(),
                    callerRounds.indices.joinToString { "%.1f/%.1f".format(callerRounds[it], loopRounds[it]) },
                )
            "%s | %d B writes | caller %.1f B/write | loop %.1f B/write | resumes %.3f/write | caller CPU %.2f ms/MiB | loop CPU %.2f ms/MiB | rounds %s"
                .format(
                    shape.label,
                    size,
                    counted.caller,
                    counted.loop,
                    (dispatcher.dispatches.get() - resumes) / n,
                    (mx.getThreadCpuTime(me) - callerCpu) / 1e6 / mib,
                    (mx.getThreadCpuTime(loop) - loopCpu) / 1e6 / mib,
                    counted.rounds,
                ) to counted
        }.startCoroutine(Continuation(dispatcher + Job()) { done.complete(it) })
        val (line, counted) = done.get(300, TimeUnit.SECONDS).getOrThrow()
        println("[write copy] $line")
        // The loop is shared: the next row starts once this connection ended, so its end is not counted in that row.
        client.connection.close(QuicError.NoError)
        withTimeout(END_WAIT) { client.connection.public().awaitEnd() }
        dispatcher.close()
        return counted
    }

    private fun fill(
        into: PlatformBuffer,
        from: PlatformBuffer,
    ) {
        into.resetForWrite()
        from.position(0)
        into.write(from)
        into.resetForRead()
    }

    /** A caller's dispatcher on its own thread, counting dispatches: each one a continuation the loop resumed. */
    private class Counting(
        name: String,
    ) : CoroutineDispatcher() {
        private val queue = ArrayBlockingQueue<Runnable>(64)
        val dispatches = AtomicLong()
        private val thread =
            Thread({
                try {
                    while (true) queue.take().run()
                } catch (_: InterruptedException) {
                    // closed
                }
            }, name).apply {
                isDaemon = true
                start()
            }

        override fun dispatch(
            context: CoroutineContext,
            block: Runnable,
        ) {
            dispatches.incrementAndGet()
            queue.put(block)
        }

        fun close() = thread.interrupt()
    }

    private fun threadId(name: String): Long =
        Thread
            .getAllStackTraces()
            .keys
            .first { it.name == name }
            .id

    private companion object {
        const val CALLER = "write-copy-caller"
        const val TOTAL = 16 * 1_048_576
        const val WARM_WRITES = 256

        /** Rounds the measured writes are split into: 64 KiB writes make 64 a round. */
        const val ROUNDS = 4
        val END_WAIT = 10.seconds
    }
}

/** A buffer's remaining bytes, its size stated. */
private object Remaining : com.ditchoom.buffer.codec.Encoder<com.ditchoom.buffer.ReadBuffer> {
    override fun encode(
        buffer: com.ditchoom.buffer.WriteBuffer,
        value: com.ditchoom.buffer.ReadBuffer,
        context: com.ditchoom.buffer.codec.EncodeContext,
    ) {
        // The test's own buffer, one thread: put back where it was, so the encoder leaves the value as it found it.
        val start = value.position()
        buffer.write(value)
        value.position(start)
    }

    override fun wireSize(
        value: com.ditchoom.buffer.ReadBuffer,
        context: com.ditchoom.buffer.codec.EncodeContext,
    ): com.ditchoom.buffer.codec.WireSize =
        com.ditchoom.buffer.codec.WireSize
            .exact(value.remaining().bytes)
}

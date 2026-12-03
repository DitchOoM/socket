package com.ditchoom.socket.quic.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.flow.ReadResult
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.socket.quic.LentSend
import com.ditchoom.socket.quic.QuicError
import com.ditchoom.socket.quic.StreamWrite
import com.ditchoom.socket.quic.core.loop.LoopSet
import com.ditchoom.socket.quic.core.testing.testNetStack
import com.ditchoom.socket.quic.core.testing.withDescriptorsAbove127
import com.ditchoom.socket.quic.getOrElse
import com.ditchoom.socket.quic.network
import com.ditchoom.socket.quic.skipOnMissingNativeLib
import com.ditchoom.socket.testkit.flight.recordedBlocking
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

/**
 * What a write's copy costs, counted: 16 MiB one way in 1 KiB and 64 KiB writes through (a) the public write, which
 * copies into the stream's send queue before quiche copies it again; (b) the zero-copy write the public path had before
 * the queue (quiche reads the caller's buffer in place); (c) a send buffer lent from the connection's pool, filled by
 * the caller and handed over, which the loop gives quiche in place and returns to the pool once quiche took it. Every row fills its buffer from the same source first, as an application producing the bytes would.
 * Per write: the bytes the caller's thread and the loop allocate, the caller's resumes; per MiB: the CPU both threads
 * spent. Reported; the lent send (c), the public path, is gated.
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
        HandOver("(c) pool-lent buffer handed over, recycled after quiche took it"),
    }

    @Test
    fun theWriteShapesAreCounted() =
        recordedBlocking {
            withDescriptorsAbove127 {
                skipOnMissingNativeLib(WriteCopyAllocationTests::class) {
                    withCoreServer(onConnection = { drain(it) }) { server ->
                        for (size in listOf(1_024, 65_536)) {
                            for (shape in Shape.values()) {
                                val counted = row(server.port, shape, size)
                                if (shape == Shape.HandOver) gate(size, counted)
                            }
                        }
                    }
                }
            }
        }

    private suspend fun drain(connection: CoreConnection) {
        connection.handleStreams { stream ->
            while (true) {
                when (val read = stream.read(10.seconds)) {
                    is ReadResult.Data -> read.buffer.freeIfNeeded()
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

    /** The lent send is the public path: its allocation per write is pinned at both sizes. */
    private fun gate(
        size: Int,
        counted: Counted,
    ) {
        val (caller, loop) = if (size == 1_024) LENT_1K_CALLER_GATE to LENT_1K_LOOP_GATE else LENT_64K_CALLER_GATE to LENT_64K_LOOP_GATE
        if (counted.leastCaller > caller || counted.leastLoop > loop) {
            fail(
                "a $size B lent send allocated, in its least round, caller ${counted.leastCaller} B (gate $caller), loop " +
                    "${counted.leastLoop} B (gate $loop); rounds caller/loop B per write: ${counted.rounds}",
            )
        }
    }

    private suspend fun row(
        port: Int,
        shape: Shape,
        size: Int,
    ): Counted {
        val client = connectCore(port, loops = loops, factory = BufferFactory.network())
        val dispatcher = Counting(CALLER)
        val done = CompletableFuture<kotlin.Result<Pair<String, Counted>>>()
        suspend {
            val source =
                BufferFactory.network().allocate(size).apply {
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
                                .openStream()
                                .getOrElse { fail("not opened: $it") }
                        val mine = BufferFactory.network().allocate(size)
                        val w: suspend () -> Unit = {
                            fill(mine, source)
                            if (stream.send.write(mine) !== StreamWrite.Written) fail("not written")
                        }
                        w
                    }
                    Shape.InPlace -> {
                        val stream = client.connection.openStream()
                        val mine = BufferFactory.network().allocate(size)
                        val w: suspend () -> Unit = {
                            fill(mine, source)
                            while (mine.remaining() > 0) stream.write(mine, 10.seconds)
                        }
                        w
                    }
                    Shape.HandOver -> {
                        val stream =
                            client.connection
                                .public()
                                .openStream()
                                .getOrElse { fail("not opened: $it") }
                        val w: suspend () -> Unit = {
                            val lent = stream.send.lend(size)
                            fill(lent.bytes, source)
                            if (stream.send.send(lent) !== LentSend.Sent) fail("not sent")
                        }
                        w
                    }
                }
            repeat(WARM_WRITES) { write() }
            val mx = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean
            val me = Thread.currentThread().id
            val loop = threadId(client.loop.name)
            val callerBytes = mx.getThreadAllocatedBytes(me)
            val loopBytes = mx.getThreadAllocatedBytes(loop)
            val callerCpu = mx.getThreadCpuTime(me)
            val loopCpu = mx.getThreadCpuTime(loop)
            val resumes = dispatcher.dispatches.get()
            val perRound = writes / ROUNDS
            val callerRounds = DoubleArray(ROUNDS)
            val loopRounds = DoubleArray(ROUNDS)
            repeat(ROUNDS) { round ->
                val callerFrom = mx.getThreadAllocatedBytes(me)
                val loopFrom = mx.getThreadAllocatedBytes(loop)
                repeat(perRound) { write() }
                callerRounds[round] = (mx.getThreadAllocatedBytes(me) - callerFrom).toDouble() / perRound
                loopRounds[round] = (mx.getThreadAllocatedBytes(loop) - loopFrom).toDouble() / perRound
            }
            val n = (perRound * ROUNDS).toDouble()
            val mib = (perRound.toLong() * ROUNDS * size).toDouble() / 1_048_576
            val counted =
                Counted(
                    (mx.getThreadAllocatedBytes(me) - callerBytes) / n,
                    (mx.getThreadAllocatedBytes(loop) - loopBytes) / n,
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

        /** Rounds the measured writes are split into: 64 KiB writes make 64 a round, four of the lent cap's waits. */
        const val ROUNDS = 4
        val END_WAIT = 10.seconds

        // Measured on the JDK stack (macOS arm64, 12-03, 6 interleaved rounds, the 1 MiB lent cap): 1 KiB caller
        // 141.1-147.8 B, loop 24.3-24.8 B; 64 KiB caller 183.5-184.5 B, loop 25.0-25.1 B. The caller's share is the pool's
        // wrapper per lend plus a timed wait for room one in sixteen 64 KiB sends makes; the loop's is the pool's own
        // node per buffer returned.
        const val LENT_1K_CALLER_GATE = 160.0
        const val LENT_1K_LOOP_GATE = 30.0
        const val LENT_64K_CALLER_GATE = 200.0
        const val LENT_64K_LOOP_GATE = 30.0
    }
}

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.io.testkit.bufferOrNull
import com.ditchoom.io.testkit.isPeerFinished
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.quiche.OwnedHalfCloseable
import com.ditchoom.quic.quiche.core.demux.withCoreEchoServer
import com.ditchoom.quic.quiche.core.ready.NetStack
import com.ditchoom.quic.quiche.core.testing.PerfGates
import com.ditchoom.quic.quiche.core.testing.allocationSamples
import com.ditchoom.quic.quiche.core.testing.testNetStack
import com.ditchoom.quic.quiche.core.testing.withDescriptorsAbove127
import com.ditchoom.quic.quiche.read
import com.ditchoom.quic.read
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.testsuite.quic.skipOnMissingNativeLib
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import java.lang.management.ManagementFactory
import java.time.Instant
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReferenceArray
import java.util.concurrent.locks.LockSupport
import kotlin.coroutines.Continuation
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.startCoroutine
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration.Companion.seconds

/**
 * What the core client allocates per 64-byte echo against the 4.x server, split into the loop thread and the caller's
 * thread, measured with the JVM's per-thread allocation counter after warm-up; the server's threads are not counted.
 *
 * The harness is built not to allocate on its own account: buffers come from `BufferPool.io`, whose pool turns
 * a result buffer into a reuse, and the caller's thread takes tasks from a bounded array queue, which allocates no node
 * per hand-off. What is left is what a call forces on any host, all of it on the caller's thread: the continuations of
 * each suspend call, the operation object that carries a call into the connection, a parked read's wait and the watch on
 * its caller's job, the Outcome box, and, for a new stream, its handle objects and the open's continuation. The
 * loop answers a parked read without allocating, so its bytes do not depend on how often reads park; what it allocates is
 * the connection's timer re-arms, 0 to 7 bytes per echo. The caller's counter repeats to within a few percent across
 * runs: about 780 to 830 and 1,950 to 2,090 bytes on JDK 21 and 25. The gates leave a margin above that for JIT inlining
 * that differs by JDK and host. The test holds 160 descriptors first, so the JDK selector's boxed descriptor per wake
 * (16 B, design 9.3) is in every run and the gates include it.
 *
 * The bytes of objects whose class is in `com.ditchoom.quic.quiche.core` are reported from a JFR allocation sample as
 * what the core itself allocates on the caller's thread. A sample is an estimate that swings by a factor of two between
 * runs, so it is printed and listed in a failure message, never gated.
 */
class CoreQuicAllocationTests {
    @Test
    fun anEchoOnOneStreamAllocatesOnlyWhatTheCallersApiForces() =
        measure("one stream", OneStream, loopGate = loopGate(LOOP_GATE_ONE, JDK_LOOP_GATE_ONE), callerGate = CALLER_GATE_ONE)

    @Test
    fun anEchoOnANewStreamAllocatesOnlyWhatTheCallersApiForces() =
        measure("new stream per echo", NewStream, loopGate = loopGate(LOOP_GATE_NEW, JDK_LOOP_GATE_NEW), callerGate = CALLER_GATE_NEW)

    /**
     * The loop's gate on this process's stack. The native stack boxes nothing (under 2 B/echo measured on macOS); the
     * JDK stack, left on Windows only, adds the selector's boxed descriptor per wake.
     */
    private fun loopGate(
        native: Int,
        jdk: Int,
    ): Int =
        when (testNetStack) {
            is NetStack.Native -> native
            is NetStack.Jdk -> jdk
        }

    /** One echo from the caller's side. */
    private sealed interface Shape {
        suspend fun echo(
            connection: CoreConnection,
            shared: com.ditchoom.quic.quiche.QuicByteStream,
            payload: PlatformBuffer,
        )
    }

    private object OneStream : Shape {
        override suspend fun echo(
            connection: CoreConnection,
            shared: com.ditchoom.quic.quiche.QuicByteStream,
            payload: PlatformBuffer,
        ) = roundTrip(shared, payload)
    }

    private object NewStream : Shape {
        override suspend fun echo(
            connection: CoreConnection,
            shared: com.ditchoom.quic.quiche.QuicByteStream,
            payload: PlatformBuffer,
        ) {
            val stream = connection.openStream()
            roundTrip(stream, payload)
            (stream as OwnedHalfCloseable).finishWriting()
            val end = stream.read(10.seconds)
            if (!end.isPeerFinished()) fail("the server must finish its side once ours is finished: $end")
        }
    }

    private fun measure(
        name: String,
        shape: Shape,
        loopGate: Int,
        callerGate: Int,
    ) = recordedBlocking {
        withDescriptorsAbove127 {
            skipOnMissingNativeLib(CoreQuicAllocationTests::class) {
                withClosingEchoServer { port ->
                    val client = connectCore(port, factory = BufferPool.io)
                    val dispatcher = ArrayQueueDispatcher(CALLER_THREAD)
                    val payload =
                        BufferPool.io.allocate(PAYLOAD.bytes).apply {
                            repeat(PAYLOAD) { writeByte(it.toByte()) }
                            resetForRead()
                        }
                    val done = CompletableFuture<kotlin.Result<Report>>()
                    suspend { run(client, shape, payload) }
                        .startCoroutine(Continuation(dispatcher + Job()) { done.complete(it) })
                    val report = done.get(120, TimeUnit.SECONDS).getOrThrow()
                    println(
                        "[core quic allocation: $name] loop %.1f B/echo, caller core-owned %.1f B/echo, caller total %.1f B/echo\n%s"
                            .format(
                                report.loop,
                                report.callerCore,
                                report.caller,
                                report.where,
                            ),
                    )
                    val test = name.replace(' ', '-')
                    PerfGates.record(
                        CoreQuicAllocationTests::class.java,
                        test,
                        "loop-bytes",
                        report.loop,
                        loopGate.toDouble(),
                        "B-per-echo",
                    )
                    PerfGates.record(
                        CoreQuicAllocationTests::class.java,
                        test,
                        "caller-bytes",
                        report.caller,
                        callerGate.toDouble(),
                        "B-per-echo",
                    )
                    client.connection.close(QuicError.NoError)
                    dispatcher.close()
                    assertTrue(
                        report.loop <= loopGate && report.caller <= callerGate,
                        "$name: loop %.1f B/echo (gate %d), caller total %.1f (gate %d), caller core-owned %.1f (not gated), sampled from:\n%s"
                            .format(
                                report.loop,
                                loopGate,
                                report.caller,
                                callerGate,
                                report.callerCore,
                                report.where,
                            ),
                    )
                }
            }
        }
    }

    /** Runs on the caller's thread: warms up, then counts the bytes each of the client's two threads allocates. */
    private suspend fun run(
        client: CoreClient,
        shape: Shape,
        payload: PlatformBuffer,
    ): Report {
        val threads = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean
        val shared = client.connection.openStream()
        repeat(WARM_UP) { shape.echo(client.connection, shared, payload) }
        val loopId = threadId(client.loop.name)
        val callerId = Thread.currentThread().id
        val recording = jdk.jfr.Recording()
        recording.enable("jdk.ObjectAllocationSample").with("throttle", "off").withStackTrace()
        recording.start()
        val loopBefore = threads.getThreadAllocatedBytes(loopId)
        val callerBefore = threads.getThreadAllocatedBytes(callerId)
        val from = Instant.now()
        repeat(MEASURED) { shape.echo(client.connection, shared, payload) }
        val callerBytes = (threads.getThreadAllocatedBytes(callerId) - callerBefore).toDouble() / MEASURED
        val loopBytes = (threads.getThreadAllocatedBytes(loopId) - loopBefore).toDouble() / MEASURED
        recording.stop()
        return breakdown(recording, from, loopBytes, callerBytes)
    }

    /** An echo server that finishes its side of a stream once the client finishes its own, so streams are released. */
    internal suspend fun withClosingEchoServer(body: suspend CoroutineScope.(port: Int) -> Unit) {
        withCoreEchoServer { server -> body(server.port) }
    }

    private class Report(
        val loop: Double,
        val caller: Double,
        val callerCore: Double,
        val where: String,
    )

    private fun threadId(name: String): Long =
        Thread
            .getAllStackTraces()
            .keys
            .first { it.name == name }
            .id

    /**
     * The allocation sites on the client's two threads since [from]: the top ones in bytes per echo, and the caller's
     * bytes of objects whose class is the core's own, other than this test's.
     */
    private fun breakdown(
        recording: jdk.jfr.Recording,
        from: Instant,
        loop: Double,
        caller: Double,
    ): Report {
        val dump =
            java.nio.file.Files
                .createTempFile("core-quic", ".jfr")
        recording.dump(dump)
        val sites = HashMap<String, Long>()
        var callerCore = 0L
        allocationSamples(dump) { it.startsWith(LOOP_THREAD) || it == CALLER_THREAD }
            .filter { it.startTime >= from }
            .forEach { e ->
                val all = e.stackTrace?.frames.orEmpty()
                val frames =
                    all.take(7).joinToString(" < ") {
                        "${it.method.type.name.substringAfterLast('.')}.${it.method.name}"
                    }
                if (e.thread?.javaName == CALLER_THREAD && isCore(e.getClass("objectClass").name)) callerCore += e.getLong("weight")
                sites.merge("[${e.thread?.javaName}] ${e.getClass("objectClass").name} @ $frames", e.getLong("weight"), Long::plus)
            }
        java.nio.file.Files
            .delete(dump)

        // The loop's few bytes per echo are listed on their own: the caller's sites crowd them out of the overall top.
        fun top(
            of: Map<String, Long>,
            count: Int,
        ) = of.entries
            .sortedByDescending { it.value }
            .take(count)
            .joinToString("\n") { "  ${it.value / MEASURED} B/echo (${it.value} B) ${it.key}" }
        val where =
            top(sites, 30) + "\n  on the loop:\n" + top(sites.filterKeys { it.startsWith("[$LOOP_THREAD") }, 15)
        return Report(loop, caller, callerCore.toDouble() / MEASURED, where)
    }

    private fun isCore(className: String) = className.startsWith("com.ditchoom.quic.quiche.core.") && !className.startsWith(TEST_CLASS)

    private companion object {
        const val CALLER_THREAD = "core-alloc-caller"
        const val TEST_CLASS = "com.ditchoom.quic.quiche.core.edge.CoreQuicAllocationTests"
        const val LOOP_GATE_ONE = 8
        const val JDK_LOOP_GATE_ONE = 130
        const val CALLER_GATE_ONE = 736
        const val LOOP_GATE_NEW = 8
        const val JDK_LOOP_GATE_NEW = 260
        const val CALLER_GATE_NEW = 2_391
        const val PAYLOAD = 64
        const val WARM_UP = 5_000
        const val MEASURED = 20_000
    }
}

/** Writes [payload] on [stream] and reads it back, releasing each result buffer. */
private suspend fun roundTrip(
    stream: com.ditchoom.quic.quiche.QuicByteStream,
    payload: PlatformBuffer,
) {
    payload.position(0)
    stream.writeAvailable(payload, 10.seconds)
    var received = 0
    while (received < payload.limit()) {
        val result = stream.read(10.seconds)
        val resultBytes = result.bufferOrNull() ?: fail("the echo ended early: $result")
        received += resultBytes.remaining()
        resultBytes.freeIfNeeded()
    }
}

/**
 * Runs a caller's tasks on one thread of its own, taking them from a bounded array queue so a hand-off allocates no
 * queue node. The queue holds the few tasks one sequential caller has in flight. An idle thread parks by
 * [LockSupport], which allocates nothing: a blocking take would make a condition node on the caller's thread every time
 * it waited, and the gates would count the dispatcher's wait as the caller's.
 */
internal class ArrayQueueDispatcher(
    name: String,
) : CoroutineDispatcher() {
    /**
     * A ring of [CAPACITY] slots, claimed by a compare-and-set on [tail] and read by the one thread: no lock, so the thread
     * that hands a task (the loop's) never parks, and nothing is allocated for a task.
     */
    private val ring = AtomicReferenceArray<Runnable>(CAPACITY)
    private val tail = AtomicLong()
    private val head = AtomicLong()

    /** Tasks dispatched and not yet taken, counted beside the queue so a probe reads it without taking the queue's lock. */
    private val queued = AtomicInteger()

    /** The one thread the tasks run on, until it is interrupted. */
    val thread =
        Thread({
            val me = Thread.currentThread()
            while (!me.isInterrupted) {
                val task = take()
                if (task == null) {
                    LockSupport.park(this)
                } else {
                    queued.decrementAndGet()
                    task.run()
                }
            }
        }, name).apply { isDaemon = true }

    /** How many tasks wait for [thread]. */
    val depth: Int get() = queued.get()

    init {
        thread.start()
    }

    override fun dispatch(
        context: CoroutineContext,
        block: Runnable,
    ) {
        while (true) {
            val at = tail.get()
            check(at - head.get() < CAPACITY) { "the dispatcher holds $CAPACITY tasks: its thread is not keeping up" }
            if (tail.compareAndSet(at, at + 1)) {
                queued.incrementAndGet()
                ring.set((at % CAPACITY).toInt(), block)
                break
            }
        }
        LockSupport.unpark(thread)
    }

    /** The thread's: the oldest task handed and published, or none. */
    private fun take(): Runnable? {
        val at = head.get()
        val slot = (at % CAPACITY).toInt()
        val task = ring.get(slot) ?: return null
        ring.set(slot, null)
        head.set(at + 1)
        return task
    }

    fun close() = thread.interrupt()

    companion object {
        /** How many tasks wait for [thread] at most. */
        const val CAPACITY = 64
    }
}

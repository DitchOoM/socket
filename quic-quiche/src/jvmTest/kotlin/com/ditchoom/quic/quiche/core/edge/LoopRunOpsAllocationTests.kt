package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.io.testkit.bufferOrNull
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.quiche.QuicByteStream
import com.ditchoom.quic.quiche.core.testing.RealClock
import com.ditchoom.quic.quiche.core.testing.RealTime
import com.ditchoom.quic.quiche.core.testing.allocationSamples
import com.ditchoom.quic.quiche.core.testing.loopGateOfThisStack
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.testshared.AllocationWindows
import com.ditchoom.testsuite.quic.skipOnMissingNativeLib
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainCoroutineDispatcher
import java.time.Instant
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlin.coroutines.Continuation
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.startCoroutine
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration.Companion.seconds

private val realClock = RealClock(RealTime.Cost)

/**
 * What the loop allocates per 64-byte echo when it runs every write and read itself. A caller on a main dispatcher hands
 * each call to the loop, which is also where a call lands whenever its caller finds the loop inside the connection: how
 * often that happens depends on the host's speed, so the loop's side of a call must allocate nothing for the loop's
 * bytes per echo to hold on a slow host as on a fast one.
 */
class LoopRunOpsAllocationTests {
    @Test
    fun anEchoWhoseCallsTheLoopRunsAllocatesNothingOnTheLoop() =
        recordedBlocking {
            skipOnMissingNativeLib(LoopRunOpsAllocationTests::class) {
                CoreQuicAllocationTests().withClosingEchoServer { port ->
                    val client = connectCore(realClock, port, factory = BufferPool.io, loops = realClock.loops)
                    val main = ArrayQueueMain()
                    val payload =
                        BufferPool.io.allocate(PAYLOAD.bytes).apply {
                            repeat(PAYLOAD) { writeByte(it.toByte()) }
                            resetForRead()
                        }
                    val done = CompletableFuture<Result<Pair<Double, String>>>()
                    suspend { measure(client, payload) }.startCoroutine(Continuation(main + Job()) { done.complete(it) })
                    val (loop, where) = done.get(120, TimeUnit.SECONDS).getOrThrow()
                    println("[core loop-run allocation] loop %.2f B/echo\n%s".format(loop, where))
                    client.connection.close(QuicError.NoError)
                    main.close()
                    val gate = loopGateOfThisStack(LOOP_GATE, JDK_LOOP_GATE)
                    assertTrue(
                        loop <= gate,
                        "the loop allocated %.2f B per echo it ran (gate %.1f), sampled from:\n%s".format(loop, gate, where),
                    )
                }
            }
        }

    private suspend fun measure(
        client: CoreClient,
        payload: PlatformBuffer,
    ): Pair<Double, String> {
        val stream = client.connection.openStream()
        repeat(WARM_UP) { echo(stream, payload) }
        val loopId =
            Thread
                .getAllStackTraces()
                .keys
                .first { it.name == client.loop.name }
                // id, not threadId() (JDK 19): the allocation lanes include JDK 17.
                .id
        // A call that finds the loop inside is left for it: on a main dispatcher no caller ever holds the connection.
        val handedBefore = client.conn.counts.handedToLoop + client.conn.counts.leftForHolder
        val inPlaceBefore = client.conn.counts.enteredInPlace
        val recording = jdk.jfr.Recording()
        recording.enable("jdk.ObjectAllocationSample").with("throttle", "off").withStackTrace()
        recording.start()
        val from = Instant.now()
        // The loop's smallest of ROUNDS rounds: a one-off charged to it in one round (class loading of a first report) is no cost per echo.
        val loop =
            AllocationWindows
                .roundsOn(longArrayOf(loopId), ROUNDS) { repeat(MEASURED / ROUNDS) { echo(stream, payload) } }
                .smallest(0)
                .toDouble() / (MEASURED / ROUNDS)
        recording.stop()
        val handed = client.conn.counts.handedToLoop + client.conn.counts.leftForHolder - handedBefore
        if (handed < MEASURED) fail("the loop must run the calls: $handed handed to it in $MEASURED echoes")
        val inPlace = client.conn.counts.enteredInPlace - inPlaceBefore
        if (inPlace != 0L) fail("a main-dispatcher caller never enters: $inPlace entries in $MEASURED echoes")
        return loop to sites(recording, from, client.loop.name)
    }

    /** The loop's allocation sites since [from], in bytes per echo. */
    private fun sites(
        recording: jdk.jfr.Recording,
        from: Instant,
        loopName: String,
    ): String {
        val dump =
            java.nio.file.Files
                .createTempFile("core-loop-run", ".jfr")
        recording.dump(dump)
        val sites = HashMap<String, Long>()
        allocationSamples(dump) { it == loopName }
            .filter { it.startTime >= from }
            .forEach { e ->
                val frames =
                    e.stackTrace?.frames.orEmpty().take(6).joinToString(" < ") {
                        "${it.method.type.name.substringAfterLast('.')}.${it.method.name}"
                    }
                sites.merge("${e.getClass("objectClass").name} @ $frames", e.getLong("weight"), Long::plus)
            }
        java.nio.file.Files
            .delete(dump)
        return sites.entries
            .sortedByDescending { it.value }
            .take(15)
            .joinToString("\n") { "  ${it.value / MEASURED} B/echo ${it.key}" }
    }

    /** A main dispatcher on a thread of its own, so every call it makes is handed to the loop. */
    private class ArrayQueueMain : MainCoroutineDispatcher() {
        private val inner = ArrayQueueDispatcher(MAIN_THREAD)
        override val immediate: MainCoroutineDispatcher get() = this

        override fun dispatch(
            context: CoroutineContext,
            block: Runnable,
        ) = inner.dispatch(context, block)

        fun close() = inner.close()
    }

    private companion object {
        const val MAIN_THREAD = "core-loop-run-main"
        const val PAYLOAD = 64
        const val WARM_UP = 5_000
        const val MEASURED = 20_000
        const val ROUNDS = 4

        /** JIT noise; the loop's own share of a call is meant to be zero. */
        const val LOOP_GATE = 1.0

        /** The JDK stack's boxed descriptor per selector wake: 31.9 B/echo measured on Windows (run 44471687771). */
        const val JDK_LOOP_GATE = 64.0
    }
}

/** Writes [payload] on [stream] and reads it back, releasing each result buffer. */
private suspend fun echo(
    stream: QuicByteStream,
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

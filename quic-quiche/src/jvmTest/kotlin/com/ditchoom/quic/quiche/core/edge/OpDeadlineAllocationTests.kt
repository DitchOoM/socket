package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.io.testkit.bufferOrNull
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.network
import com.ditchoom.quic.quiche.QuicByteStream
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.testsuite.quic.skipOnMissingNativeLib
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import java.lang.management.ManagementFactory
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlin.coroutines.Continuation
import kotlin.coroutines.startCoroutine
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * A read that parks with a finite bound allocates what one with no bound does, on the caller's thread and the loop's
 * together: its deadline is a slot the connection lends and takes back, made once, not a node per parking.
 */
class OpDeadlineAllocationTests {
    @Test
    fun aParkedReadWithABoundAllocatesWhatOneWithoutABoundDoes() =
        recordedBlocking {
            skipOnMissingNativeLib(OpDeadlineAllocationTests::class) {
                withEchoServer { port ->
                    val client = connectCore(port, factory = BufferFactory.network())
                    val dispatcher = ArrayQueueDispatcher(CALLER_THREAD)
                    val done = CompletableFuture<kotlin.Result<Pair<Double, Double>>>()
                    suspend {
                        val stream = client.connection.openStream()
                        val payload = payload()
                        val threads = listOf(threadId(CALLER_THREAD), threadId(client.loop.name))
                        // One run, the two reads alternating in short batches: whatever drifts over it (compilation tiers, the
                        // collector, the loop's wakeups) lands on both sums alike, which two separate runs cannot promise.
                        val bean = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean
                        repeat(WARM_UP) {
                            parkedEcho(stream, payload, 10.seconds)
                            parkedEcho(stream, payload, Duration.INFINITE)
                        }
                        var boundedBytes = 0L
                        var unboundedBytes = 0L
                        repeat(BATCHES) {
                            boundedBytes += allocatedBy(bean, threads) { repeat(BATCH) { parkedEcho(stream, payload, 10.seconds) } }
                            unboundedBytes +=
                                allocatedBy(bean, threads) { repeat(BATCH) { parkedEcho(stream, payload, Duration.INFINITE) } }
                        }
                        val echoes = (BATCHES * BATCH).toDouble()
                        boundedBytes / echoes to unboundedBytes / echoes
                    }.startCoroutine(Continuation(dispatcher + Job()) { done.complete(it) })
                    val (bounded, unbounded) = done.get(120, TimeUnit.SECONDS).getOrThrow()
                    client.connection.close(QuicError.NoError)
                    dispatcher.close()
                    println("[core op deadline allocation] %.1f B/echo bounded, %.1f B/echo unbounded".format(bounded, unbounded))
                    assertTrue(
                        bounded <= unbounded + MORE_AT_MOST,
                        "a parked read with a bound allocated %.1f B/echo, one without %.1f".format(bounded, unbounded),
                    )
                }
            }
        }

    /** The read parks before the write, so it waits with its bound armed until the echo arrives. */
    private suspend fun parkedEcho(
        stream: QuicByteStream,
        payload: PlatformBuffer,
        bound: Duration,
    ) {
        coroutineScope {
            val read = async(start = CoroutineStart.UNDISPATCHED) { stream.read(bound) }
            payload.position(0)
            stream.write(payload, 10.seconds)
            val result = read.await()
            val resultBytes = result.bufferOrNull() ?: fail("the echo ended early: $result")
            resultBytes.freeIfNeeded()
        }
    }

    private suspend fun allocatedBy(
        bean: com.sun.management.ThreadMXBean,
        threads: List<Long>,
        batch: suspend () -> Unit,
    ): Long {
        val before = threads.sumOf { bean.getThreadAllocatedBytes(it) }
        batch()
        return threads.sumOf { bean.getThreadAllocatedBytes(it) } - before
    }

    private fun payload(): PlatformBuffer =
        BufferFactory.network().allocate(PAYLOAD.bytes).apply {
            repeat(PAYLOAD) { writeByte(it.toByte()) }
            resetForRead()
        }

    private fun threadId(name: String): Long =
        Thread
            .getAllStackTraces()
            .keys
            .first { it.name == name }
            .id

    private companion object {
        const val CALLER_THREAD = "op-deadline-caller"
        const val PAYLOAD = 64
        const val WARM_UP = 2_000
        const val BATCH = 50
        const val BATCHES = 160
        const val MORE_AT_MOST = 8
    }
}

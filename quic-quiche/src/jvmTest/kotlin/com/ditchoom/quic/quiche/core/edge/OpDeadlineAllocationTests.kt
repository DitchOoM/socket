package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.io.Deadline
import com.ditchoom.outcome.getOrElse
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.QuicStream
import com.ditchoom.quic.SendEnd
import com.ditchoom.quic.getOrElse
import com.ditchoom.quic.quiche.core.testing.RealClock
import com.ditchoom.quic.quiche.core.testing.RealTime
import com.ditchoom.quic.read
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.testshared.AllocationWindows
import com.ditchoom.testsuite.quic.skipOnMissingNativeLib
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlin.coroutines.Continuation
import kotlin.coroutines.startCoroutine
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration.Companion.seconds

private val realClock = RealClock(RealTime.Cost)

/**
 * A read that parks with a finite bound allocates what one with no bound does, on the caller's thread and the loop's
 * together: its deadline is a slot the connection lends and takes back, made once, not a node per parking.
 */
class OpDeadlineAllocationTests {
    @Test
    fun aParkedReadWithABoundAllocatesWhatOneWithoutABoundDoes() =
        recordedBlocking {
            skipOnMissingNativeLib(OpDeadlineAllocationTests::class) {
                withEchoServer(realClock) { port ->
                    val client = connectCore(realClock, port, factory = BufferPool.io, loops = realClock.loops)
                    val dispatcher = ArrayQueueDispatcher(CALLER_THREAD)
                    val done = CompletableFuture<kotlin.Result<AllocationWindows.Phases>>()
                    suspend {
                        val stream =
                            client.connection
                                .public()
                                .open()
                                .getOrElse { fail("no stream: $it") }
                        val payload = payload()
                        val threads = listOf(threadId(CALLER_THREAD), threadId(client.loop.name))
                        // One run, the two reads alternating in short batches: whatever drifts over it (compilation tiers, the
                        // collector, the loop's wakeups) lands on both sums alike, which two separate runs cannot promise.
                        repeat(WARM_UP) {
                            parkedEcho(stream, payload, BOUND)
                            parkedEcho(stream, payload, Deadline.UntilClosed)
                        }
                        // The caller's and the loop's bytes together, in each batch of the two (phase 0 bounded, 1 unbounded): each is judged by
                        // its middle batch, which a one-off charge does not move, and by the average, which sees a rare one. Never by the
                        // smallest of each half: an echo that comes back before its caller reaches await() costs one listener less (208 B),
                        // so the smallest batch of one half is a lucky one, and two such batches compare luck, not the read.
                        AllocationWindows.phasesOnThreads(threads.toLongArray(), BATCHES, 2) { batch ->
                            batch.measure(0) { repeat(BATCH) { parkedEcho(stream, payload, BOUND) } }
                            batch.measure(1) { repeat(BATCH) { parkedEcho(stream, payload, Deadline.UntilClosed) } }
                        }
                    }.startCoroutine(Continuation(dispatcher + Job()) { done.complete(it) })
                    val batches = done.get(120, TimeUnit.SECONDS).getOrThrow()
                    client.connection.close(QuicError.NoError)
                    dispatcher.close()
                    listOf("bounded", "unbounded").forEachIndexed { phase, name ->
                        println("[core op deadline allocation] $name, B/echo in each batch: ${batches.all(phase).map { it / BATCH }}")
                    }
                    moreAtMost("middle batch", batches.median(0).toDouble() / BATCH, batches.median(1).toDouble() / BATCH)
                    val echoes = (BATCHES * BATCH).toDouble()
                    moreAtMost("average", batches.total(0) / echoes, batches.total(1) / echoes)
                }
            }
        }

    private fun moreAtMost(
        which: String,
        bounded: Double,
        unbounded: Double,
    ) {
        println("[core op deadline allocation] $which: %.1f B/echo bounded, %.1f B/echo unbounded".format(bounded, unbounded))
        assertTrue(
            bounded <= unbounded + MORE_AT_MOST,
            "a parked read with a bound allocated %.1f B/echo in its $which, one without %.1f".format(bounded, unbounded),
        )
    }

    /** The read parks before the write, so it waits with its bound armed until the echo arrives. */
    private suspend fun parkedEcho(
        stream: QuicStream,
        payload: PlatformBuffer,
        bound: Deadline,
    ) {
        coroutineScope {
            val read = async(start = CoroutineStart.UNDISPATCHED) { stream.receive.seam.read(bound) { it.remaining() } }
            payload.position(0)
            stream.send.seam.write(payload, SendEnd.More)
            read.await().getOrElse { fail("the echo ended early: $it") }
        }
    }

    private fun payload(): PlatformBuffer =
        BufferPool.io.allocate(PAYLOAD.bytes).apply {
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
        /** Made once: a bound is its caller's object, not the read's. */
        val BOUND = Deadline.Within(10.seconds)
        const val CALLER_THREAD = "op-deadline-caller"
        const val PAYLOAD = 64
        const val WARM_UP = 2_000
        const val BATCH = 50
        const val BATCHES = 160
        const val MORE_AT_MOST = 8
    }
}

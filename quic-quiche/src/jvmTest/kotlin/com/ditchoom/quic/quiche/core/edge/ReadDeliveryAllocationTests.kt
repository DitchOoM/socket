package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.io.testkit.bufferOrNull
import com.ditchoom.outcome.Outcome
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
import kotlin.time.Duration.Companion.seconds

/**
 * Where a read's answer is paid for: on the caller's thread, whether the read found its bytes in place or waited parked
 * until the loop received them. A read the loop answers allocates nothing there, so how often reads park, which is how
 * fast the host is, adds nothing to the loop's bytes per echo.
 *
 * Both echoes let the loop idle for the same time, once each, so the loop's bytes differ only by who answered the read;
 * an answer's state and result box (48 B per parked echo) do not fit in the margin. The kinds alternate over [ROUNDS]
 * rounds, so the loop's own time-driven idle allocation (about 31 B/echo on Windows) falls on both alike.
 */
class ReadDeliveryAllocationTests {
    @Test
    fun aReadTheLoopAnswersAllocatesWhatAReadAnsweredInPlaceDoesOnTheLoop() =
        recordedBlocking {
            skipOnMissingNativeLib(ReadDeliveryAllocationTests::class) {
                withEchoServer { port ->
                    val client = connectCore(port, factory = BufferFactory.network())
                    val dispatcher = ArrayQueueDispatcher(CALLER_THREAD)
                    val done = CompletableFuture<kotlin.Result<Pair<List<Double>, List<Double>>>>()
                    suspend {
                        val stream = client.connection.openStream()
                        val payload = payload()
                        val loop = threadId(client.loop.name)
                        repeat(WARM_UP) {
                            parkedEcho(stream, payload)
                            inPlaceEcho(stream, payload)
                        }
                        val parked = ArrayList<Double>(ROUNDS)
                        val inPlace = ArrayList<Double>(ROUNDS)
                        repeat(ROUNDS) {
                            parked += loopBytesPerEcho(loop) { parkedEcho(stream, payload) }
                            inPlace += loopBytesPerEcho(loop) { inPlaceEcho(stream, payload) }
                        }
                        parked to inPlace
                    }.startCoroutine(Continuation(dispatcher + Job()) { done.complete(it) })
                    val (parked, inPlace) = done.get(120, TimeUnit.SECONDS).getOrThrow()
                    client.connection.close(QuicError.NoError)
                    dispatcher.close()
                    val rounds = "parked ${perRound(parked)}; in place ${perRound(inPlace)}"
                    println("[core read delivery allocation] loop B/echo per round: $rounds")
                    assertTrue(
                        parkedWithinMargin(parked, inPlace),
                        "loop %.1f B/echo at least when the read waited parked, %.1f when it found its bytes (parked more by at most %.0f); %s"
                            .format(parked.min(), inPlace.min(), PARKED_MORE_AT_MOST, rounds),
                    )
                }
            }
        }

    /** The read parks before the write, so the loop answers it when the echo arrives; then the loop idles. */
    private suspend fun parkedEcho(
        stream: QuicByteStream,
        payload: PlatformBuffer,
    ) {
        coroutineScope {
            val read = async(start = CoroutineStart.UNDISPATCHED) { stream.read(10.seconds) }
            payload.position(0)
            stream.write(payload, 10.seconds)
            release(read.await())
        }
        Thread.sleep(IDLE_MILLIS)
    }

    /** The read starts after the echo had time to arrive, so it mostly finds its bytes and answers in place. */
    private suspend fun inPlaceEcho(
        stream: QuicByteStream,
        payload: PlatformBuffer,
    ) {
        payload.position(0)
        stream.write(payload, 10.seconds)
        Thread.sleep(IDLE_MILLIS)
        release(stream.read(10.seconds))
    }

    private fun release(result: Outcome<ReadBuffer>) {
        val resultBytes = result.bufferOrNull() ?: fail("the echo ended early: $result")
        if (resultBytes.remaining() != PAYLOAD) fail("the echo came back in pieces: ${resultBytes.remaining()} bytes")
        resultBytes.freeIfNeeded()
    }

    private suspend fun loopBytesPerEcho(
        loop: Long,
        echo: suspend () -> Unit,
    ): Double {
        val threads = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean
        val before = threads.getThreadAllocatedBytes(loop)
        repeat(ECHOES) { echo() }
        return (threads.getThreadAllocatedBytes(loop) - before).toDouble() / ECHOES
    }

    private fun perRound(bytes: List<Double>): String = bytes.joinToString { "%.1f".format(it) }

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
        const val CALLER_THREAD = "read-delivery-caller"
        const val PAYLOAD = 64
        const val WARM_UP = 1_000
        const val ROUNDS = 8
        const val ECHOES = 300
        const val IDLE_MILLIS = 1L
    }
}

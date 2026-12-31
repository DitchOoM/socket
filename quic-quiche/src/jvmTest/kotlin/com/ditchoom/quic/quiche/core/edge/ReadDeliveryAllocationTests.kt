package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.outcome.getOrElse
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.QuicStream
import com.ditchoom.quic.ScopedRead
import com.ditchoom.quic.SendEnd
import com.ditchoom.quic.getOrElse
import com.ditchoom.quic.quiche.core.testing.RealClock
import com.ditchoom.quic.quiche.core.testing.RealTime
import com.ditchoom.quic.read
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.testshared.AllocationWindows
import com.ditchoom.testsuite.quic.skipOnMissingNativeLib
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlin.coroutines.Continuation
import kotlin.coroutines.startCoroutine
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.test.fail

private val realClock = RealClock(RealTime.Cost)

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
                withEchoServer(realClock) { port ->
                    val client = connectCore(realClock, port, factory = BufferPool.io, loops = realClock.loops)
                    val dispatcher = ArrayQueueDispatcher(CALLER_THREAD)
                    val done = CompletableFuture<kotlin.Result<Pair<List<Double>, List<Double>>>>()
                    suspend {
                        val stream =
                            client.connection
                                .public()
                                .open()
                                .getOrElse { fail("no stream: $it") }
                        val payload = payload()
                        val writer = CoroutineScope(dispatcher + Job())
                        val loop = threadId(client.loop.name)
                        repeat(WARM_UP) {
                            parkedEcho(stream, payload, writer)
                            inPlaceEcho(stream, payload)
                        }
                        val parked = ArrayList<Double>(ROUNDS)
                        val inPlace = ArrayList<Double>(ROUNDS)
                        repeat(ROUNDS) {
                            parked += loopBytesPerEcho(loop) { parkedEcho(stream, payload, writer) }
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

    /**
     * The read parks before the write, which another job makes: the loop answers it when the echo arrives, then idles. The
     * read's own job has no watcher beside the read's: with one, letting the read's go costs a 16 B marker of kotlinx's
     * job list, on the loop.
     */
    private suspend fun parkedEcho(
        stream: QuicStream,
        payload: PlatformBuffer,
        writer: CoroutineScope,
    ) {
        writer.launch {
            payload.position(0)
            stream.send.seam.write(payload, SendEnd.More)
        }
        release(stream.receive.seam.read { it.remaining() })
        Thread.sleep(IDLE_MILLIS)
    }

    /** The read starts after the echo had time to arrive, so it mostly finds its bytes and answers in place. */
    private suspend fun inPlaceEcho(
        stream: QuicStream,
        payload: PlatformBuffer,
    ) {
        payload.position(0)
        stream.send.seam.write(payload, SendEnd.More)
        Thread.sleep(IDLE_MILLIS)
        release(stream.receive.seam.read { it.remaining() })
    }

    private fun release(result: ScopedRead<Int>) {
        val bytes = result.getOrElse { fail("the echo ended early: $it") }
        if (bytes != PAYLOAD) fail("the echo came back in pieces: $bytes bytes")
    }

    private suspend fun loopBytesPerEcho(
        loop: Long,
        echo: suspend () -> Unit,
    ): Double {
        // ECHOES echoes in ROUND_COUNT shorter rounds; the loop's smallest round is what it allocates for every echo.
        return AllocationWindows
            .roundsOn(
                longArrayOf(loop),
                ROUND_COUNT,
            ) { repeat(ECHOES / ROUND_COUNT) { echo() } }
            .smallest(0)
            .toDouble() /
            (ECHOES / ROUND_COUNT)
    }

    private fun perRound(bytes: List<Double>): String = bytes.joinToString { "%.1f".format(it) }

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
        const val CALLER_THREAD = "read-delivery-caller"
        const val PAYLOAD = 64
        const val WARM_UP = 1_000
        const val ROUNDS = 8
        const val ROUND_COUNT = 4
        const val ECHOES = 300
        const val IDLE_MILLIS = 1L
    }
}

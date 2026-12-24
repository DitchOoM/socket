package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.io.read
import com.ditchoom.outcome.getOrElse
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.SendEnd
import com.ditchoom.quic.getOrElse
import com.ditchoom.quic.quiche.core.testing.RealClock
import com.ditchoom.quic.quiche.core.testing.RealTime
import com.ditchoom.quic.read
import com.ditchoom.quic.write
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.testkit.jit.settledRounds
import com.ditchoom.testshared.AllocationWindows
import com.ditchoom.testsuite.quic.skipOnMissingNativeLib
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.test.fail

private val realClock = RealClock(RealTime.Cost)

/**
 * What one read of a stream costs the caller's thread, exactly, by the thread's own allocation counter: the read's suspend
 * frame, the dispatcher's wrapper of the caller's continuation, the parked read, and the job's watch (a node and its handler).
 * Every read parks on the connection's loop for its bytes, so a read that finds them held and one that waits for them make
 * the same objects; each is gated on its own, on the seam read and the public stream's scoped read, so a frame that
 * grows for one of the two shows. A gate is the measured number, never raised.
 *
 * Named `*AllocationTests`: `coreAllocationTest` runs it with `-Xbatch`, and a round during which code was compiled is not counted.
 */
class ReadFrameAllocationTests {
    @Test
    fun aReadOfHeldBytesAndAReadThatWaitsAllocateTheirGates() =
        recordedBlocking {
            skipOnMissingNativeLib(ReadFrameAllocationTests::class) {
                withEchoServer(realClock) { port ->
                    val client = connectCore(realClock, port, factory = BufferPool.io, loops = realClock.loops)
                    val (send, receive) =
                        client.connection
                            .public()
                            .open()
                            .getOrElse { fail("no stream: $it") }
                    val payload = payload()

                    suspend fun sendOn(path: Path) {
                        payload.position(0)
                        path.write(payload)
                    }

                    suspend fun held(
                        path: Path,
                        round: AllocationWindows.Round,
                        phase: Int,
                    ) {
                        sendOn(path)
                        Thread.sleep(SETTLE_MILLIS)
                        round.measure(phase) { path.read() }
                    }

                    // The read starts and parks inside the window; the echo is written after it, and the answer lands outside it.
                    suspend fun waiting(
                        path: Path,
                        round: AllocationWindows.Round,
                        phase: Int,
                    ) = coroutineScope {
                        // Made before the window: whether the JIT keeps this lambda's instance (it is a Function2, 40 B) or
                        // removes it depends on how much of the JVM's profile the earlier tests changed, and it is the test's, not the read's.
                        val body: suspend CoroutineScope.() -> Unit = { path.read() }
                        lateinit var pending: Deferred<Unit>
                        round.measure(phase) { pending = async(start = CoroutineStart.UNDISPATCHED, block = body) }
                        sendOn(path)
                        pending.await()
                    }

                    // What starting a coroutine on its own costs, taken off a waiting read's window.
                    suspend fun empty(
                        round: AllocationWindows.Round,
                        phase: Int,
                    ) = coroutineScope {
                        lateinit var pending: Deferred<Unit>
                        round.measure(phase) { pending = async(start = CoroutineStart.UNDISPATCHED) { } }
                        pending.await()
                    }

                    val seam =
                        Path(
                            write = { send.write(it, SendEnd.More).fold({ }, { fail("not written: $it") }) },
                            read = { receive.seam.read { it.position(it.limit()) }.getOrElse { fail("no bytes: $it") } },
                        )
                    val public =
                        Path(
                            write = { send.write(it, SendEnd.More).fold({ }, { fail("not written: $it") }) },
                            // Unit, not the byte count: a count past 127 is a boxed Integer per read that only C2 removes, and the read is not what makes it.
                            read = { receive.read { skip() }.getOrElse { fail("no bytes: $it") } },
                        )
                    val paths = listOf(seam, public)
                    // A round's phases: the held read and the waiting read of each path (two apiece), then the empty coroutine's cost.
                    val emptyPhase = 2 * paths.size

                    suspend fun round(round: AllocationWindows.Round) {
                        empty(round, emptyPhase)
                        paths.forEachIndexed { i, path ->
                            held(path, round, 2 * i)
                            waiting(path, round, 2 * i + 1)
                        }
                    }
                    repeat(WARM_UP) { AllocationWindows.roundOn(phases = emptyPhase + 1) { round(it) } }
                    val rows = settledRounds(ROUNDS) { AllocationWindows.roundOn(phases = emptyPhase + 1) { round(it) } }
                    val least =
                        paths.indices.map { path ->
                            Cost(
                                AllocationWindows.smallest(rows, 2 * path),
                                AllocationWindows.smallest(rows, 2 * path + 1, less = emptyPhase),
                            )
                        }
                    println(
                        "[core read allocation] smallest of ${rows.size} rounds: " +
                            listOf("seam", "public").zip(least).joinToString("; ") { (name, c) ->
                                "$name held ${c.held} B, waiting ${c.waiting} B"
                            },
                    )
                    client.connection.close(QuicError.NoError)
                    listOf("seam" to SEAM_MAX, "public" to PUBLIC_MAX).forEachIndexed { i, (name, max) ->
                        assertTrue(
                            least[i].held <= max.held,
                            "a $name read of held bytes allocated ${least[i].held} B, more than ${max.held}",
                        )
                        assertTrue(
                            least[i].waiting <= max.waiting,
                            "a $name read that waited allocated ${least[i].waiting} B, more than ${max.waiting}",
                        )
                    }
                }
            }
        }

    private class Cost(
        val held: Long,
        val waiting: Long,
    )

    private class Path(
        val write: suspend (PlatformBuffer) -> Unit,
        val read: suspend () -> Unit,
    )

    private fun payload(): PlatformBuffer =
        BufferPool.io.allocate(PAYLOAD.bytes).apply {
            repeat(PAYLOAD) { writeByte(it.toByte()) }
            resetForRead()
        }

    private companion object {
        const val PAYLOAD = 64
        const val WARM_UP = 1_500
        const val ROUNDS = 20
        const val SETTLE_MILLIS = 2L

        // The measured numbers, C2 (`-Xbatch`), smallest of the settled rounds, the same run alone and after the rest of
        // `coreAllocationTest`. A waiting read's window ends at the park.
        val SEAM_MAX = Cost(held = 256, waiting = 232)
        val PUBLIC_MAX = Cost(held = 264, waiting = 240)
    }
}

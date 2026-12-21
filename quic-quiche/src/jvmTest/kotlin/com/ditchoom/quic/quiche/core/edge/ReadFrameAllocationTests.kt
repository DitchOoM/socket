package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.io.read
import com.ditchoom.io.testkit.bufferOrNull
import com.ditchoom.outcome.getOrElse
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.SendEnd
import com.ditchoom.quic.getOrElse
import com.ditchoom.quic.read
import com.ditchoom.quic.write
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.testkit.jit.settledRounds
import com.ditchoom.testshared.AllocationWindows
import com.ditchoom.testsuite.quic.skipOnMissingNativeLib
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration.Companion.seconds

/**
 * What one read of a stream costs the caller's thread, exactly, by the thread's own allocation counter: the read's suspend
 * frame, the dispatcher's wrapper of the caller's continuation, the parked read, and the job's watch (a node and its handler).
 * Every read parks on the connection's loop for its bytes, so a read that finds them held and one that waits for them make
 * the same objects; each is gated on its own, on the seam read, the public stream's scoped read and the core's own read, so a frame
 * that grows for one of the two shows. A gate is the measured number, never raised.
 *
 * Named `*AllocationTests`: `coreAllocationTest` runs it with `-Xbatch`, and a round during which code was compiled is not counted.
 */
class ReadFrameAllocationTests {
    @Test
    fun aReadOfHeldBytesAndAReadThatWaitsAllocateTheirGates() =
        recordedBlocking {
            skipOnMissingNativeLib(ReadFrameAllocationTests::class) {
                withEchoServer { port ->
                    val client = connectCore(port, factory = BufferPool.io)
                    val (send, receive) =
                        client.connection
                            .public()
                            .open()
                            .getOrElse { fail("no stream: $it") }
                    val stream = client.connection.openStream()
                    val payload = payload()

                    fun allocated() = AllocationWindows.allocatedBytes()

                    suspend fun sendOn(path: Path) {
                        payload.position(0)
                        path.write(payload)
                    }

                    suspend fun held(path: Path): Long {
                        sendOn(path)
                        Thread.sleep(SETTLE_MILLIS)
                        val before = allocated()
                        path.read()
                        return allocated() - before
                    }

                    // The read starts and parks inside the window; the echo is written after it, and the answer lands outside it.
                    suspend fun waiting(path: Path): Long =
                        coroutineScope {
                            // Made before the window: whether the JIT keeps this lambda's instance (it is a Function2, 40 B) or
                            // removes it depends on how much of the JVM's profile the earlier tests changed, and it is the test's, not the read's.
                            val body: suspend CoroutineScope.() -> Unit = { path.read() }
                            val before = allocated()
                            val pending = async(start = CoroutineStart.UNDISPATCHED, block = body)
                            val cost = allocated() - before
                            sendOn(path)
                            pending.await()
                            cost
                        }

                    // What starting a coroutine on its own costs, taken off a waiting read's window.
                    suspend fun empty(): Long =
                        coroutineScope {
                            val before = allocated()
                            val pending = async(start = CoroutineStart.UNDISPATCHED) { }
                            val cost = allocated() - before
                            pending.await()
                            cost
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
                    val core =
                        Path(
                            write = { stream.writeAvailable(it, 10.seconds) },
                            read = { (stream.read(10.seconds).bufferOrNull() ?: fail("the core's read ended")).freeIfNeeded() },
                        )
                    val paths = listOf(seam, public, core)
                    repeat(WARM_UP) {
                        paths.forEach {
                            held(it)
                            waiting(it)
                        }
                        empty()
                    }
                    val rows =
                        settledRounds(ROUNDS) {
                            val emptyCost = empty()
                            paths.map { Cost(held(it), waiting(it) - emptyCost) }
                        }
                    val least = paths.indices.map { path -> Cost(rows.minOf { it[path].held }, rows.minOf { it[path].waiting }) }
                    println(
                        "[core read allocation] smallest of ${rows.size} rounds: " +
                            listOf("seam", "public", "core").zip(least).joinToString("; ") { (name, c) ->
                                "$name held ${c.held} B, waiting ${c.waiting} B"
                            },
                    )
                    client.connection.close(QuicError.NoError)
                    listOf("seam" to SEAM_MAX, "public" to PUBLIC_MAX, "core" to CORE_MAX).forEachIndexed { i, (name, max) ->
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
        val CORE_MAX = Cost(held = 360, waiting = 304)
    }
}

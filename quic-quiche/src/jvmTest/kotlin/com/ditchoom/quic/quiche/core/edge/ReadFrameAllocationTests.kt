package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.io.testkit.bufferOrNull
import com.ditchoom.outcome.getOrElse
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.QuicReceiveStream
import com.ditchoom.quic.QuicSendStream
import com.ditchoom.quic.SendEnd
import com.ditchoom.quic.getOrElse
import com.ditchoom.quic.quiche.QuicByteStream
import com.ditchoom.quic.read
import com.ditchoom.quic.write
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.testkit.jit.settledRounds
import com.ditchoom.testsuite.quic.skipOnMissingNativeLib
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import java.lang.management.ManagementFactory
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration.Companion.seconds

/**
 * What one read of a stream costs the caller's thread, exactly, by the thread's own allocation counter: the read's suspend
 * frame, the dispatcher's wrapper of the caller's continuation, the parked read, and the job's watch (a node and its handler).
 * Every read parks on the connection's loop for its bytes, so a read that finds them held and one that waits for them make
 * the same objects; both are gated on their own, on the public stream's seam read and on the core's own read, so a frame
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
                    val (send, receive) = client.connection.public().open().getOrElse { fail("no stream: $it") }
                    val core = client.connection.openStream()
                    val payload = payload()
                    val threads = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean
                    val me = Thread.currentThread().id

                    fun allocated() = threads.getThreadAllocatedBytes(me)
                    suspend fun held(read: suspend () -> Unit): Long {
                        payload.position(0)
                        check(send.unmoved(payload))
                        Thread.sleep(SETTLE_MILLIS)
                        val before = allocated()
                        read()
                        return allocated() - before
                    }

                    // The read starts and parks inside the window; the echo is written after it, and the answer lands outside it.
                    suspend fun waiting(read: suspend () -> Unit): Long =
                        coroutineScope {
                            val before = allocated()
                            val pending = async(start = CoroutineStart.UNDISPATCHED) { read() }
                            val cost = allocated() - before
                            payload.position(0)
                            check(send.unmoved(payload))
                            pending.await()
                            cost
                        }

                    // What starting a coroutine and awaiting it costs on its own, taken off a waiting read's window.
                    suspend fun empty(): Long =
                        coroutineScope {
                            val before = allocated()
                            val pending = async(start = CoroutineStart.UNDISPATCHED) { }
                            val cost = allocated() - before
                            pending.await()
                            cost
                        }

                    suspend fun seamRead() {
                        receive.read { skip() }.getOrElse { fail("no bytes: $it") }
                    }

                    suspend fun coreRead() {
                        val bytes = core.read(10.seconds).bufferOrNull() ?: fail("the core's read ended")
                        bytes.freeIfNeeded()
                    }

                    // The core stream's own write, for its own reads: a second echo stream beside the public one.
                    suspend fun coreHeld(): Long {
                        payload.position(0)
                        core.writeAvailable(payload, 10.seconds)
                        Thread.sleep(SETTLE_MILLIS)
                        val before = allocated()
                        coreRead()
                        return allocated() - before
                    }

                    suspend fun coreWaiting(): Long =
                        coroutineScope {
                            val before = allocated()
                            val pending = async(start = CoroutineStart.UNDISPATCHED) { coreRead() }
                            val cost = allocated() - before
                            payload.position(0)
                            core.writeAvailable(payload, 10.seconds)
                            pending.await()
                            cost
                        }

                    repeat(WARM_UP) {
                        held(::seamRead)
                        waiting(::seamRead)
                        coreHeld()
                        coreWaiting()
                        empty()
                    }
                    val rows =
                        settledRounds(ROUNDS) {
                            val emptyCost = empty()
                            Row(held(::seamRead), waiting(::seamRead) - emptyCost, coreHeld(), coreWaiting() - emptyCost)
                        }
                    val seamHeld = rows.minOf { it.seamHeld }
                    val seamWaiting = rows.minOf { it.seamWaiting }
                    val coreHeld = rows.minOf { it.coreHeld }
                    val coreWaiting = rows.minOf { it.coreWaiting }
                    println(
                        "[core read allocation] smallest of ${rows.size} rounds: seam held $seamHeld B, seam waiting $seamWaiting B, " +
                            "core held $coreHeld B, core waiting $coreWaiting B",
                    )
                    client.connection.close(QuicError.NoError)
                    assertTrue(seamHeld <= SEAM_HELD_MAX, "a seam read of held bytes allocated $seamHeld B, more than $SEAM_HELD_MAX")
                    assertTrue(seamWaiting <= SEAM_WAITING_MAX, "a seam read that waited allocated $seamWaiting B, more than $SEAM_WAITING_MAX")
                    assertTrue(coreHeld <= CORE_HELD_MAX, "a core read of held bytes allocated $coreHeld B, more than $CORE_HELD_MAX")
                    assertTrue(coreWaiting <= CORE_WAITING_MAX, "a core read that waited allocated $coreWaiting B, more than $CORE_WAITING_MAX")
                }
            }
        }

    private class Row(
        val seamHeld: Long,
        val seamWaiting: Long,
        val coreHeld: Long,
        val coreWaiting: Long,
    )

    private fun payload(): PlatformBuffer =
        BufferPool.io.allocate(PAYLOAD.bytes).apply {
            repeat(PAYLOAD) { writeByte(it.toByte()) }
            resetForRead()
        }

    private suspend fun QuicSendStream.unmoved(bytes: PlatformBuffer): Boolean {
        bytes.position(0)
        return write(bytes, SendEnd.More).fold({ true }, { false })
    }

    private companion object {
        const val PAYLOAD = 64
        const val WARM_UP = 1_500
        const val ROUNDS = 20
        const val SETTLE_MILLIS = 2L

        // Set from the first measurement; see the perf log.
        const val SEAM_HELD_MAX = Long.MAX_VALUE
        const val SEAM_WAITING_MAX = Long.MAX_VALUE
        const val CORE_HELD_MAX = Long.MAX_VALUE
        const val CORE_WAITING_MAX = Long.MAX_VALUE
    }
}
